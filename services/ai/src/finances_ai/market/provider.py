"""Market data: the one place quotes come from (M7, D-18).

A provider answers "what is this symbol worth right now, and what did it close at yesterday" for a
list of symbols. That is all the rest of the system needs: the API stores the answers as a time
series, evaluates alerts against them, and shows holdings at their latest quote beside the value
the last positions file gave them. Prices are ``Decimal`` — they are money-adjacent and feed a
NUMERIC column — and never floats, which is why every vendor float is converted through ``str``.

Two providers. ``AlpacaProvider`` calls Alpaca's market-data API, whose free tier serves the IEX
feed for any account holder, funded or not, and whose paper-trading account is where M7b's orders
go. ``FakeProvider`` answers deterministically from a small table, for tests and for a stack with
no vendor keys, and says so in every response so a fake price can never be mistaken for a real one.

Selection is by environment (``MARKET_DATA_PROVIDER``): ``none`` is the default and the endpoint
answers 503, because a service that silently served fake prices in production would be a worse
outcome than one that said it had no data.
"""

from __future__ import annotations

import math
import os
import random
import re
from collections.abc import Callable
from datetime import UTC, date, datetime, time, timedelta
from decimal import Decimal, InvalidOperation
from fractions import Fraction
from time import monotonic
from typing import Protocol
from zoneinfo import ZoneInfo

import httpx

from finances_ai.market.trading_days import trading_days
from finances_ai.models import Bar, DailyClose, LiveQuote, Quote

PROVIDER_VARIABLE = "MARKET_DATA_PROVIDER"
ALPACA_DATA_URL = "https://data.alpaca.markets"
NEW_YORK = ZoneInfo("America/New_York")
TIMEFRAME_MINUTES = {"1Min": 1, "5Min": 5, "15Min": 15, "1Hour": 60, "1Day": None}
SESSION_OPEN = time(9, 30)
SESSION_CLOSE = time(16, 0)
CENT = Decimal("0.01")
# When to stop starting requests for one refresh. With a 10 second timeout on the last of them and
# 10 more for the second source, a refresh stays inside the 30 seconds the API waits.
SECONDS_FOR_SNAPSHOTS = 8.0
# The longest one request for crypto prices may take. It is asked for in what the shares left over.
SECONDS_FOR_ONE_CRYPTO_REQUEST = 5.0
# A crypto pair as Alpaca and Fidelity both write one: ZZC/USD. The coin's letters alone can be a
# fund's ticker.
_CRYPTO = re.compile(r"^[A-Z0-9]{2,10}/[A-Z]{3,4}$")


def is_crypto(symbol: str) -> bool:
    return _CRYPTO.match(symbol) is not None


class MarketDataError(RuntimeError):
    """The vendor answered, and the answer was a refusal or nonsense."""


class MarketDataUnavailable(RuntimeError):
    """No provider is configured. The API reads this as 'market data is off', not as a fault."""

    def __init__(self) -> None:
        super().__init__(
            f"{PROVIDER_VARIABLE} is 'none'. Set it to 'alpaca' with ALPACA_API_KEY and "
            "ALPACA_API_SECRET to watch prices, or 'fake' for a stack with no vendor."
        )


class Provider(Protocol):
    name: str

    def quotes(self, symbols: list[str]) -> tuple[list[Quote], list[str]]:
        """Quotes for the symbols it could price, and a warning for each one it could not."""

    def crypto_quotes(
        self, pairs: list[str], seconds: float
    ) -> tuple[list[Quote], list[str], list[str]]:
        """The latest trade of each crypto pair, a warning for each that came without a price, and
        the pairs it does not have. ``MarketDataError`` when it could not be asked, which says
        nothing about any of them."""

    def live(self, symbols: list[str]) -> list[LiveQuote]:
        """The latest bid and ask, and the latest trade, each with its own time. One it does not
        have is not in the list. ``MarketDataError`` when it could not be asked."""

    def bars(self, symbol: str, timeframe: str, start: datetime, end: datetime) -> list[Bar]:
        """OHLCV history for one symbol, oldest first (M7c). Empty when the vendor has none."""

    def closes(self, symbol: str, start: date, end: date) -> list[DailyClose] | None:
        """What one share closed at on each day, unadjusted, oldest first. Empty when there is
        nothing in those dates; None when the provider says it does not know the symbol."""


def session_bars(day: date, timeframe: str) -> list[datetime]:
    """The bar timestamps of one regular New York session, in UTC.

    Intraday bars are stamped at their open, 09:30 onwards, and stop before 16:00; the daily bar
    is stamped at the close. Weekends are skipped; exchange holidays are not known here, so a
    fake series has a few sessions a real one would not — harmless for what it is for.
    """
    if day.weekday() >= 5:
        return []
    minutes = TIMEFRAME_MINUTES[timeframe]
    if minutes is None:
        return [datetime.combine(day, SESSION_CLOSE, NEW_YORK).astimezone(UTC)]
    stamps = []
    at = datetime.combine(day, SESSION_OPEN, NEW_YORK)
    close = datetime.combine(day, SESSION_CLOSE, NEW_YORK)
    while at < close:
        stamps.append(at.astimezone(UTC))
        at += timedelta(minutes=minutes)
    return stamps


def _day_range(start: date, end: date) -> tuple[datetime, datetime]:
    """Two New York calendar days as the moments they begin and end."""
    return (
        datetime.combine(start, time.min, NEW_YORK),
        datetime.combine(end, time.max, NEW_YORK),
    )


def _day_ends(start: datetime) -> datetime:
    """When a daily crypto bar that began at ``start`` ends.

    Alpaca documents no hour for it. Its bars have been seen to begin at midnight in Chicago, so
    whichever of these clocks reads midnight is taken at its word, which keeps the two days a year
    that are not 24 hours long right as well. Anything else is a day later.
    """
    for zone in (ZoneInfo("America/Chicago"), NEW_YORK, UTC):
        local = start.astimezone(zone)
        if local.time() == time.min:
            return datetime.combine(local.date() + timedelta(days=1), time.min, zone).astimezone(
                UTC
            )
    return start + timedelta(days=1)


def _as_closes(raw: list[Bar], split_adjusted: list[Bar], source: str) -> list[DailyClose]:
    """Raw daily bars as closes, with the splits read from where the adjusted ones diverge.

    Alpaca has no split column on its bars. The raw price over the split-adjusted one changes only
    across a split, and by exactly its factor, give or take the cent both are rounded to; under
    four percent is that rounding on a cheap share and not a split.
    """

    # A daily bar is stamped at midnight in New York. Its trading day is the date there; in UTC
    # it could be another.
    def day(bar: Bar) -> date:
        return bar.ts.astimezone(NEW_YORK).date()

    adjusted = {day(b): b.close for b in split_adjusted}
    out: list[DailyClose] = []
    before: Decimal | None = None
    for bar in raw:
        factor = Decimal(1)
        if adjusted.get(day(bar)):
            ratio = bar.close / adjusted[day(bar)]
            if before is not None and abs(before / ratio - 1) > Decimal("0.04"):
                factor = _simple_ratio(before / ratio)
            before = ratio
        out.append(DailyClose(date=day(bar), close=bar.close, split_factor=factor, source=source))
    return out


def _simple_ratio(factor: Decimal) -> Decimal:
    """9.9987 is ten for one and 0.0501 one for twenty, when that is within a percent."""
    whole = factor if factor >= 1 else 1 / factor
    near = Fraction(whole).limit_denominator(10)
    simple = Decimal(near.numerator) / Decimal(near.denominator)
    best = simple if abs(simple / whole - 1) < Decimal("0.01") else whole
    return (best if factor >= 1 else 1 / best).quantize(Decimal("0.00000001"))


def _decimal(value: object) -> Decimal | None:
    if value is None:
        return None
    try:
        return Decimal(str(value))
    except InvalidOperation:
        return None


def _price(value: object) -> Decimal | None:
    """A price somebody could have paid: a number above zero, or nothing."""
    price = _decimal(value)
    return price if price is not None and price.is_finite() and price > 0 else None


def _stamp(value: object) -> datetime | None:
    """A moment with its zone, or nothing."""
    try:
        at = datetime.fromisoformat(str(value).replace("Z", "+00:00"))
    except ValueError:
        return None
    return at if at.tzinfo else None


def clean_symbols(symbols: list[str]) -> list[str]:
    seen: list[str] = []
    for symbol in symbols:
        upper = symbol.strip().upper()
        if upper and upper not in seen:
            seen.append(upper)
    return seen


class FakeProvider:
    """Deterministic prices, labelled as such.

    A fixed table for a handful of symbols, and a price derived from the letters for anything else,
    so a test can watch any symbol it likes and get the same number every time. ``source`` on every
    quote is ``fake``; the API carries that through, and the screen shows it.

    Like the vendor it stands in for, it has no mutual funds (five letters ending in X): those
    come from the fake closes, so the fallback runs on a vendorless stack too. ``UNPRICED`` is
    what neither has, the stand-in for a plan's own trust fund.
    """

    name = "fake"
    UNPRICED = frozenset({"PLANTRUST"})
    # Splits ten for one on this day, so a stack with no vendor has one to look at.
    SPLITS = ("ZZSPLIT", date(2026, 6, 10), 10)

    _TABLE: dict[str, tuple[str, str]] = {
        "AAPL": ("189.30", "187.10"),
        "MSFT": ("412.05", "415.60"),
        "FXAIX": ("201.44", "200.90"),
        "SPAXX": ("1.00", "1.00"),
    }

    def quotes(self, symbols: list[str]) -> tuple[list[Quote], list[str]]:
        now = datetime.now(UTC)
        quotes = []
        warnings = []
        for symbol in clean_symbols(symbols):
            if self._lacks(symbol):
                warnings.append(f"{symbol}: no quote from the fake provider")
                continue
            price, previous = self.price_of(symbol)
            quotes.append(
                Quote(
                    symbol=symbol,
                    price=price,
                    previous_close=previous,
                    as_of=now,
                    source=self.name,
                )
            )
        return quotes, warnings

    def crypto_quotes(
        self, pairs: list[str], seconds: float
    ) -> tuple[list[Quote], list[str], list[str]]:
        quotes, warnings = self.quotes(pairs)
        chicago = ZoneInfo("America/Chicago")
        midnight = datetime.combine(datetime.now(chicago).date(), time.min, chicago)
        ended = midnight.astimezone(UTC)
        return [q.model_copy(update={"previous_close_at": ended}) for q in quotes], warnings, []

    def live(self, symbols: list[str]) -> list[LiveQuote]:
        now = datetime.now(UTC)
        return [
            LiveQuote(
                symbol=s,
                bid=self.price_of(s)[0] - CENT,
                ask=self.price_of(s)[0] + CENT,
                quoted_at=now,
                price=self.price_of(s)[0],
                traded_at=now,
                source=self.name,
                feed=self.name,
            )
            for s in clean_symbols(symbols)
            if not self._lacks(s)
        ]

    @classmethod
    def _lacks(cls, symbol: str) -> bool:
        return symbol in cls.UNPRICED or re.fullmatch(r"[A-Z]{4}X", symbol) is not None

    @classmethod
    def price_of(cls, symbol: str) -> tuple[Decimal, Decimal]:
        price, previous = cls._TABLE.get(symbol, cls._derived(symbol))
        return Decimal(price), Decimal(previous)

    def closes(self, symbol: str, start: date, end: date) -> list[DailyClose]:
        return [] if self._lacks(symbol) else self.closes_of(symbol, start, end)

    @classmethod
    def closes_of(cls, symbol: str, start: date, end: date) -> list[DailyClose]:
        """One price per calendar day, the same whatever range it is asked for in.

        ``bars`` is a walk from the first day asked about, so the same day has another price in
        another range. Here each day stands alone: a slow swell and a little noise around the
        fixed price, both from the symbol and the day.
        """
        base = cls.price_of(symbol)[0]
        crypto = is_crypto(symbol)
        every = [start + timedelta(days=i) for i in range((end - start).days + 1)]
        phase = random.Random(symbol).uniform(0, 2 * math.pi)
        name, split_on, factor = cls.SPLITS
        out = []
        for day in every if crypto else trading_days(start, end):
            swell = 0.12 * math.sin(phase + 2 * math.pi * day.toordinal() / 300)
            noise = random.Random(f"{symbol}:{day}").uniform(-0.01, 0.01)
            price = base * Decimal(str(round(1 + swell + noise, 6)))
            if symbol == name and day < split_on:
                price *= factor
            out.append(
                DailyClose(
                    date=day,
                    close=max(CENT, price.quantize(CENT)),
                    split_factor=factor if symbol == name and day == split_on else 1,
                    source=cls.name,
                    closes_at=_day_ends(
                        datetime.combine(day, time.min, ZoneInfo("America/Chicago"))
                    )
                    if crypto
                    else None,
                )
            )
        return out

    @staticmethod
    def _derived(symbol: str) -> tuple[str, str]:
        cents = sum(ord(ch) for ch in symbol) % 9000 + 1000
        return f"{cents / 100:.2f}", f"{(cents - 37) / 100:.2f}"

    def bars(self, symbol: str, timeframe: str, start: datetime, end: datetime) -> list[Bar]:
        """A deterministic random walk with a slow swell, so crossovers and breakouts happen.

        Seeded by symbol and timeframe: the same request gives the same bars forever, which is
        what a test needs and what makes two backtests comparable. Nothing about it resembles any
        market, and every result built on it says so.
        """
        symbol = symbol.strip().upper()
        rng = random.Random(f"{symbol}:{timeframe}")
        price = float(self._TABLE.get(symbol, self._derived(symbol))[0])
        minutes = TIMEFRAME_MINUTES[timeframe]
        sigma = 0.012 if minutes is None else 0.0009 * math.sqrt(minutes)
        swell_period = 40 if minutes is None else max(60, 390 // minutes * 3)
        out: list[Bar] = []
        day = start.astimezone(NEW_YORK).date()
        last = end.astimezone(NEW_YORK).date()
        i = 0
        while day <= last:
            for stamp in session_bars(day, timeframe):
                if stamp < start or stamp > end:
                    continue
                move = rng.gauss(0, sigma) + sigma * 0.6 * math.sin(2 * math.pi * i / swell_period)
                open_ = price
                close = max(0.5, open_ * (1 + move))
                high = max(open_, close) * (1 + abs(rng.gauss(0, sigma / 2)))
                low = min(open_, close) * (1 - abs(rng.gauss(0, sigma / 2)))
                out.append(
                    Bar(
                        ts=stamp,
                        open=Decimal(str(round(open_, 2))).quantize(CENT),
                        high=Decimal(str(round(high, 2))).quantize(CENT),
                        low=Decimal(str(round(max(low, 0.01), 2))).quantize(CENT),
                        close=Decimal(str(round(close, 2))).quantize(CENT),
                        volume=rng.randint(1_000, 100_000),
                    )
                )
                price = close
                i += 1
            day += timedelta(days=1)
        return out


class AlpacaProvider:
    """Alpaca market data, ``GET /v2/stocks/snapshots``.

    One request for every symbol. A snapshot carries the latest trade, the day's bar and the
    previous day's bar; the latest trade's price is the quote and the previous daily close is what
    "change today" is measured against. The free tier's feed is IEX, which sees a fraction of
    volume but real prices; ``ALPACA_FEED`` selects it explicitly rather than letting the vendor
    default decide.

    Symbols the vendor does not know come back absent from the response rather than as an error,
    so each one becomes a warning — never a silent gap. A symbol it calls *invalid* is different:
    one of those refuses the whole request, so a plan's made-up fund code in a positions file
    would take every other price down with it. It is dropped and the rest are asked for again.
    """

    name = "alpaca"

    def __init__(
        self,
        key: str,
        secret: str,
        base_url: str = ALPACA_DATA_URL,
        feed: str = "iex",
        transport: httpx.BaseTransport | None = None,
    ) -> None:
        if not key or not secret:
            raise MarketDataError("Alpaca needs ALPACA_API_KEY and ALPACA_API_SECRET")
        self.feed = feed
        self._client = httpx.Client(
            base_url=base_url,
            headers={"APCA-API-KEY-ID": key, "APCA-API-SECRET-KEY": secret},
            timeout=10.0,
            transport=transport,
        )

    def quotes(self, symbols: list[str]) -> tuple[list[Quote], list[str]]:
        wanted = clean_symbols(symbols)
        if not wanted:
            return [], []
        started = monotonic()
        body = self._snapshots(wanted, lambda symbols: self._ask(symbols, started), self._read)

        quotes: list[Quote] = []
        warnings: list[str] = []
        for symbol in wanted:
            snapshot = body.get(symbol)
            quote = self._from_snapshot(symbol, snapshot) if isinstance(snapshot, dict) else None
            if quote is None:
                warnings.append(self._no_quote(symbol))
            else:
                quotes.append(quote)
        return quotes, warnings

    def live(self, symbols: list[str]) -> list[LiveQuote]:
        """The same snapshots, read for what a buyer would have paid. On the free feed the bid and
        ask are one exchange's own, and it sends 0 for a side nobody is quoting: that is no ask, and
        never an ask of nothing."""
        wanted = clean_symbols(symbols)
        if not wanted:
            return []
        started = monotonic()
        try:
            body = self._snapshots(wanted, lambda asked: self._ask(asked, started), self._read)
        except ValueError as exc:
            raise MarketDataError("Alpaca answered something that is not a snapshot map") from exc
        return [self._live(s, body[s]) for s in wanted if isinstance(body.get(s), dict)]

    def _live(self, symbol: str, snapshot: dict) -> LiveQuote:
        quote = snapshot.get("latestQuote")
        trade = snapshot.get("latestTrade")
        quote = quote if isinstance(quote, dict) else {}
        trade = trade if isinstance(trade, dict) else {}
        bid, ask, price = _price(quote.get("bp")), _price(quote.get("ap")), _price(trade.get("p"))
        return LiveQuote(
            symbol=symbol,
            bid=bid,
            ask=ask,
            quoted_at=_stamp(quote.get("t")) if bid is not None or ask is not None else None,
            price=price,
            traded_at=_stamp(trade.get("t")) if price is not None else None,
            source=self.name,
            feed=self.feed,
        )

    def _snapshots(
        self,
        wanted: list[str],
        ask: Callable[[list[str]], httpx.Response],
        read: Callable[[httpx.Response], dict],
    ) -> dict:
        """The snapshot map for every symbol Alpaca will take.

        Seen live on 2026-12-24: 22 symbols, one of them with digits in it, and the whole answer
        was a 400 with ``{"message": "code=400, message=invalid symbol: XQ1001"}``. No rule for
        what counts as valid is documented, so none is guessed at here. Whatever it names is
        dropped and the rest are asked for again; each round drops at least one, so it ends. A
        400 that names nothing is answered by asking one symbol at a time, once.
        """
        asked = list(wanted)
        while asked:
            response = ask(asked)
            if response.status_code != 400:
                return read(response)
            invalid = self._invalid(response, asked)
            if not invalid:
                return self._one_by_one(asked, ask, read)
            asked = [s for s in asked if s not in invalid]
        return {}

    @staticmethod
    def _one_by_one(
        asked: list[str],
        ask: Callable[[list[str]], httpx.Response],
        read: Callable[[httpx.Response], dict],
    ) -> dict:
        found: dict = {}
        refused = 0
        for symbol in asked:
            response = ask([symbol])
            if response.status_code == 400:
                refused += 1
            else:
                found.update(read(response))
        if refused == len(asked):
            # Not one symbol's fault, so it must not be read as "Alpaca has none of these".
            raise MarketDataError("Alpaca answered 400")
        return found

    def _ask(self, symbols: list[str], started: float) -> httpx.Response:
        if monotonic() - started > SECONDS_FOR_SNAPSHOTS:
            raise MarketDataError("Alpaca took too long; the next refresh will try again")
        try:
            return self._client.get(
                "/v2/stocks/snapshots", params={"symbols": ",".join(symbols), "feed": self.feed}
            )
        except httpx.HTTPError as exc:
            raise MarketDataError(f"Alpaca could not be reached ({type(exc).__name__})") from exc

    def crypto_quotes(
        self, pairs: list[str], seconds: float
    ) -> tuple[list[Quote], list[str], list[str]]:
        """``GET /v1beta3/crypto/us/snapshots``
        (https://docs.alpaca.markets/reference/cryptosnapshots-1).

        The stock address calls a pair invalid, so these are asked for apart, once for all of them.
        Written from the documentation, not from a live answer. The price is the latest trade and
        never the day's bar, whose stamp is when the day began and not when anything traded. A pair
        that is absent from a well-formed answer, or that is called invalid, is one Alpaca does not
        have. Any other answer is "could not ask".
        """
        wanted = clean_symbols(pairs)
        if not wanted:
            return [], [], []
        deadline = monotonic() + seconds

        def ask(symbols: list[str]) -> httpx.Response:
            left = deadline - monotonic()
            if left <= 0:
                raise MarketDataError("there was no time left to ask")
            try:
                return self._client.get(
                    "/v1beta3/crypto/us/snapshots",
                    params={"symbols": ",".join(symbols)},
                    timeout=min(left, SECONDS_FOR_ONE_CRYPTO_REQUEST),
                )
            except httpx.HTTPError as exc:
                raise MarketDataError(
                    f"Alpaca could not be reached ({type(exc).__name__})"
                ) from exc

        found = self._snapshots(wanted, ask, self._read_crypto)
        quotes: list[Quote] = []
        warnings: list[str] = []
        absent = [pair for pair in wanted if pair not in found]
        for pair in wanted:
            if pair in absent:
                continue
            quote = self._crypto_quote(pair, found[pair])
            if quote is None:
                warnings.append(f"{pair}: Alpaca sent no price that could be read")
            else:
                quotes.append(quote)
        return quotes, warnings, absent

    def _read_crypto(self, response: httpx.Response) -> dict:
        try:
            snapshots = self._read(response).get("snapshots")
        except ValueError as exc:
            raise MarketDataError("Alpaca answered something that is not a snapshot map") from exc
        if not isinstance(snapshots, dict):
            raise MarketDataError("Alpaca answered without a map of crypto prices")
        return snapshots

    def _crypto_quote(self, pair: str, snapshot: object) -> Quote | None:
        trade = snapshot.get("latestTrade") if isinstance(snapshot, dict) else None
        price = _price(trade.get("p")) if isinstance(trade, dict) else None
        if price is None:
            return None
        try:
            as_of = datetime.fromisoformat(str(trade.get("t")).replace("Z", "+00:00"))
        except ValueError:
            return None
        if as_of.tzinfo is None:
            return None
        previous = snapshot.get("prevDailyBar")
        close = _price(previous.get("c")) if isinstance(previous, dict) else None
        return Quote(
            symbol=pair,
            price=price,
            previous_close=close,
            previous_close_at=self._bar_ended(previous.get("t")) if close is not None else None,
            as_of=as_of,
            source=self.name,
        )

    @staticmethod
    def _bar_ended(stamp: object) -> datetime | None:
        """None when the bar does not say when it began. The close still stands without its hour."""
        try:
            began = datetime.fromisoformat(str(stamp).replace("Z", "+00:00"))
        except ValueError:
            return None
        return _day_ends(began) if began.tzinfo else None

    @staticmethod
    def _read(response: httpx.Response) -> dict:
        if response.status_code in (401, 403):
            raise MarketDataError("Alpaca refused the API key")
        if response.status_code == 429:
            raise MarketDataError("Alpaca rate limit reached; the next refresh will try again")
        if response.status_code >= 400:
            raise MarketDataError(f"Alpaca answered {response.status_code}")
        body = response.json()
        if not isinstance(body, dict):
            raise MarketDataError("Alpaca answered something that is not a snapshot map")
        return body

    @staticmethod
    def _no_quote(symbol: str) -> str:
        return f"{symbol}: no quote from Alpaca (unknown symbol, or no trades yet)"

    @staticmethod
    def _invalid(response: httpx.Response, asked: list[str]) -> set[str]:
        """The symbols a 400 names as invalid: ``{"message": "… invalid symbol: XQ1001"}``. A
        crypto pair may be named without its slash."""
        if response.status_code != 400:
            return set()
        _, found, named = response.text.partition("invalid symbol")
        words = set(re.findall(r"[A-Z0-9.\-/]+", named)) if found else set()
        return {s for s in asked if words & {s, s.replace("/", "")}}

    def closes(self, symbol: str, start: date, end: date) -> list[DailyClose] | None:
        # Unadjusted, where a backtest wants splits smoothed over: this is what a share was worth
        # that day, to be multiplied by the shares held that day. IEX's last trade, on the free
        # plan, which can differ by cents from the official close. The adjusted bars are asked for
        # as well, only to see where a split was.
        if is_crypto(symbol):
            return self._crypto_closes(symbol, start, end)
        days = _day_range(start, end)
        raw = self._bars(symbol, "1Day", *days, adjustment="raw")
        if not raw:
            return raw
        adjusted = self._bars(symbol, "1Day", *days, adjustment="split")
        return _as_closes(raw, adjusted or [], self.name)

    def _crypto_closes(self, symbol: str, start: date, end: date) -> list[DailyClose] | None:
        """``GET /v1beta3/crypto/us/bars`` (https://docs.alpaca.markets/reference/cryptobars-1).

        A list of bars per symbol, in ``bars``, a page at a time. The documentation does not say
        when a daily bar begins, so the hour comes from the bar's own stamp and travels with the
        price as ``closes_at``. The date in UTC is the right one for a bar that begins at midnight
        in UTC, New York or Chicago. A day that is not over has a bar too, and it is left out.

        Written from the documentation, not from a live answer. Anything it does not describe is
        "could not ask" and never a no.
        """
        params: dict[str, str | int] = {
            "symbols": symbol,
            "timeframe": "1Day",
            "start": f"{start.isoformat()}T00:00:00Z",
            "end": f"{end.isoformat()}T23:59:59Z",
            "limit": 10_000,
            "sort": "asc",
        }
        closes: dict[date, DailyClose] = {}
        now = datetime.now(UTC)
        for _ in range(60):
            try:
                response = self._client.get("/v1beta3/crypto/us/bars", params=params)
            except httpx.HTTPError as exc:
                raise MarketDataError(
                    f"Alpaca could not be reached ({type(exc).__name__})"
                ) from exc
            if self._invalid(response, [symbol]):
                return None
            try:
                body = self._read(response)
            except ValueError as exc:
                raise MarketDataError("Alpaca answered something that is not a bar list") from exc
            for raw in self._crypto_rows(body, symbol):
                close = self._crypto_close(raw)
                if close.date in closes:
                    raise MarketDataError(f"Alpaca sent two daily prices of {symbol} for one day")
                closes[close.date] = close
            token = body.get("next_page_token")
            if not token:
                return [c for _, c in sorted(closes.items()) if c.closes_at and c.closes_at <= now]
            params["page_token"] = token
        raise MarketDataError(f"Alpaca did not stop sending pages of {symbol} prices")

    @staticmethod
    def _crypto_rows(body: dict, symbol: str) -> list:
        bars = body.get("bars")
        if bars is None or bars == {}:
            return []
        rows = bars.get(symbol) if isinstance(bars, dict) else None
        if not isinstance(rows, list):
            raise MarketDataError(f"Alpaca answered without a list of prices for {symbol}")
        return rows

    def _crypto_close(self, raw: object) -> DailyClose:
        malformed = MarketDataError("Alpaca sent a crypto price that could not be read")
        if not isinstance(raw, dict):
            raise malformed
        try:
            began = datetime.fromisoformat(str(raw.get("t")).replace("Z", "+00:00"))
        except ValueError as exc:
            raise malformed from exc
        price = _decimal(raw.get("c"))
        if began.tzinfo is None or price is None or not price.is_finite() or price <= 0:
            raise malformed
        return DailyClose(
            date=began.astimezone(UTC).date(),
            close=price,
            split_factor=Decimal(1),
            source=self.name,
            closes_at=_day_ends(began),
        )

    def bars(self, symbol: str, timeframe: str, start: datetime, end: datetime) -> list[Bar]:
        """The newest bars, for a live strategy. A backtest's history is ``history.backtest_bars``:
        this feed's own history is short and thin."""
        return self._bars(symbol, timeframe, start, end, adjustment="split") or []

    def _bars(
        self, symbol: str, timeframe: str, start: datetime, end: datetime, adjustment: str
    ) -> list[Bar] | None:
        """``GET /v2/stocks/{symbol}/bars``, paged, on the configured feed. None when Alpaca calls
        the symbol invalid.

        The free tier serves IEX bars: real prices, a fraction of the volume. Pages are followed
        until the vendor stops handing out a token or a hard cap is reached — a year of minute
        bars is about a hundred thousand rows, and nothing here needs more than that.
        """
        symbol = symbol.strip().upper()
        params: dict[str, str | int] = {
            "timeframe": timeframe,
            "start": start.astimezone(UTC).isoformat().replace("+00:00", "Z"),
            "end": end.astimezone(UTC).isoformat().replace("+00:00", "Z"),
            "limit": 10_000,
            "adjustment": adjustment,
            "feed": self.feed,
            "sort": "asc",
        }
        out: list[Bar] = []
        for _ in range(60):
            try:
                response = self._client.get(f"/v2/stocks/{symbol}/bars", params=params)
            except httpx.HTTPError as exc:
                raise MarketDataError(
                    f"Alpaca could not be reached ({type(exc).__name__})"
                ) from exc
            if response.status_code in (401, 403):
                raise MarketDataError("Alpaca refused the API key")
            if response.status_code == 429:
                raise MarketDataError("Alpaca rate limit reached; try again in a minute")
            if self._invalid(response, [symbol]):
                return None
            if response.status_code >= 400:
                raise MarketDataError(f"Alpaca answered {response.status_code} for {symbol} bars")
            body = response.json()
            if not isinstance(body, dict):
                raise MarketDataError("Alpaca answered something that is not a bar list")
            for raw in body.get("bars") or []:
                bar = self._bar(raw)
                if bar is not None:
                    out.append(bar)
            token = body.get("next_page_token")
            if not token:
                break
            params["page_token"] = token
        return out

    @staticmethod
    def _bar(raw: dict) -> Bar | None:
        """One bar, or None when it has no usable price. A zero in one of the four prices used to
        be an unhandled error, which failed the whole request without a word."""
        try:
            ts = datetime.fromisoformat(str(raw.get("t")).replace("Z", "+00:00"))
        except ValueError:
            return None
        o, h, lo, c = (_price(raw.get(k)) for k in ("o", "h", "l", "c"))
        if None in (o, h, lo, c):
            return None
        return Bar(ts=ts, open=o, high=h, low=lo, close=c, volume=int(raw.get("v") or 0))

    def _from_snapshot(self, symbol: str, snapshot: dict) -> Quote | None:
        trade = snapshot.get("latestTrade") or {}
        daily = snapshot.get("dailyBar") or {}
        previous = snapshot.get("prevDailyBar") or {}
        price = _price(trade.get("p")) or _price(daily.get("c"))
        if price is None:
            return None
        stamp = trade.get("t") or daily.get("t")
        try:
            as_of = datetime.fromisoformat(str(stamp).replace("Z", "+00:00")) if stamp else None
        except ValueError:
            as_of = None
        return Quote(
            symbol=symbol,
            price=price,
            previous_close=_decimal(previous.get("c")),
            as_of=as_of or datetime.now(UTC),
            source=self.name,
        )


def provider_from_env(environ: dict[str, str] | None = None) -> Provider:
    """The configured provider, or ``MarketDataUnavailable`` when there is none.

    Read at request time rather than import time so a test can point it anywhere, and so the
    container's environment — not the build's — decides.
    """
    env = os.environ if environ is None else environ
    choice = env.get(PROVIDER_VARIABLE, "none").strip().lower()
    if choice in ("", "none", "off"):
        raise MarketDataUnavailable()
    if choice == "fake":
        return FakeProvider()
    if choice == "alpaca":
        return AlpacaProvider(
            key=env.get("ALPACA_API_KEY", ""),
            secret=env.get("ALPACA_API_SECRET", ""),
            base_url=env.get("ALPACA_DATA_URL", ALPACA_DATA_URL),
            feed=env.get("ALPACA_FEED", "iex"),
        )
    raise MarketDataError(f"{PROVIDER_VARIABLE}={choice!r} is not a provider this service knows")
