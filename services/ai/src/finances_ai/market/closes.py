"""End-of-day prices from a second source, for what the first one does not carry (D-18).

Alpaca prices US stocks and ETFs. A mutual fund has one price a day, set after the close, and
Alpaca has none of them. Tiingo's free plan does, through its end-of-day endpoint. So this is a
fallback and never a replacement: a symbol comes here only when the primary had nothing for it,
and only when the caller says it may.

This service is stateless, so WHEN a symbol may be asked again is the API's to remember
(``price_lookup``, V25). What is decided here is what one answer means: a price, "not carried"
(every source said no, and asking again in five minutes is pointless), or "could not ask", which
is a warning and is never mistaken for a no.

The arithmetic. The free plan allows 50 requests an hour, 1,000 a day and 500 symbols a month.
One symbol is one request. The API asks again for a fund every six hours, so six funds are 24
requests a day and at most 6 in any hour. It also sends at most 10 symbols per refresh and 40 an
hour, so importing a large new account cannot reach the limit either.
"""

from __future__ import annotations

import json
import re
import time as clock
from datetime import UTC, date, datetime, timedelta
from decimal import Decimal
from typing import Protocol
from urllib.parse import quote

import httpx

from finances_ai.market.provider import (
    NEW_YORK,
    PROVIDER_VARIABLE,
    SESSION_CLOSE,
    FakeProvider,
    MarketDataError,
    Provider,
    clean_symbols,
    is_crypto,
)
from finances_ai.market.trading_days import trading_days
from finances_ai.models import ClosesResponse, DailyClose, Quote
from finances_ai.symbol_models import Dividend, ShareSplit, SymbolAbout

TOKEN_VARIABLE = "TIINGO_API_TOKEN"
TIINGO_URL = "https://api.tiingo.com"
# Far enough back to hold two trading days across any holiday week, so one request gives both the
# latest close and the one before it.
LOOKBACK = timedelta(days=14)
# The API gives a whole refresh 30 seconds and the primary may use 18 of them. Past this many here,
# the rest are left for a later refresh rather than losing the prices already in hand.
SECONDS_FOR_ALL = 5.0
# What the primary may use in all, shares first and crypto in what they left.
SECONDS_FOR_PRIMARY = 18.0
SYMBOL = re.compile(r"^[A-Z0-9][A-Z0-9.\-]{0,15}$")


class SourceStopped(MarketDataError):
    """The source will refuse the next symbol too: a bad token, a spent limit, no connection."""


class CloseSource(Protocol):
    name: str
    label: str

    def latest(self, symbol: str) -> Quote | None:
        """The newest daily close, or None when the source does not carry the symbol."""

    def closes(self, symbol: str, start: date, end: date) -> list[DailyClose] | None:
        """Daily closes, oldest first. Empty when there is nothing in those dates; None when the
        source does not carry the symbol."""

    def about(self, symbol: str) -> SymbolAbout | None:
        """What the symbol is, or None when the source does not carry it."""

    def payouts(
        self, symbol: str, start: date, end: date
    ) -> tuple[list[Dividend], list[ShareSplit]] | None:
        """What it paid out and how it split, by the day it took effect; None when the source does
        not carry the symbol."""


def close_moment(day: date) -> datetime:
    """4 PM in New York on that day: the moment a close, or a fund's daily price, is for."""
    return datetime.combine(day, SESSION_CLOSE, NEW_YORK).astimezone(UTC)


class TiingoCloses:
    """``GET /tiingo/daily/{ticker}/prices`` (https://www.tiingo.com/documentation/end-of-day).

    ``close`` and not ``adjClose``. The adjusted figure rewrites past prices for every later split
    and dividend, which is right for measuring a return and wrong for "what is a share worth": it
    is a price nobody could have traded at. For a fund, ``close`` is the day's net asset value.

    The token goes in a header. The documentation also allows it in the URL, where it would end up
    in logs and in error messages.

    The documentation says nothing about errors, so they are read defensively: 404 is "not
    carried", an empty list is "nothing in those dates" (for the latest price that is the same
    no), and a refusal that arrives as a 200 with a ``detail`` is still one.
    """

    name = "tiingo"
    label = "Tiingo"

    def __init__(
        self,
        token: str,
        base_url: str = TIINGO_URL,
        transport: httpx.BaseTransport | None = None,
    ) -> None:
        self._client = httpx.Client(
            base_url=base_url,
            headers={"Authorization": f"Token {token}"},
            timeout=5.0,
            transport=transport,
        )

    def latest(self, symbol: str) -> Quote | None:
        # From the calendar in New York, where the trading day is.
        since = datetime.now(NEW_YORK).date() - LOOKBACK
        rows = self._rows(symbol, {"startDate": since.isoformat()})
        if not rows:
            return None
        day, price, split = rows[-1]
        # Across a split the day before is priced in different shares, and the "move" is not one.
        previous = rows[-2][1] if len(rows) > 1 and split in (None, Decimal(1)) else None
        return Quote(
            symbol=symbol,
            price=price,
            previous_close=previous,
            as_of=close_moment(day),
            close_date=day,
            source=self.name,
        )

    def closes(self, symbol: str, start: date, end: date) -> list[DailyClose] | None:
        rows = self._rows(symbol, {"startDate": start.isoformat(), "endDate": end.isoformat()})
        if rows is None:
            return None
        return [
            DailyClose(date=day, close=price, split_factor=split, source=self.name)
            for day, price, split in rows
        ]

    def about(self, symbol: str) -> SymbolAbout | None:
        """``GET /tiingo/daily/{ticker}``: its name, where it is listed, a description, and the
        first and last day it has prices for."""
        body = self._ask(symbol, "", {})
        if body is None:
            return None
        if not isinstance(body, dict) or "ticker" not in body:
            raise MarketDataError("Tiingo answered something that is not a description")
        return SymbolAbout(
            symbol=symbol,
            outcome="found",
            source=self.name,
            name=_words(body.get("name")),
            exchange=_words(body.get("exchangeCode")),
            description=_words(body.get("description")),
            priced_from=_day_or_none(body.get("startDate")),
            priced_to=_day_or_none(body.get("endDate")),
        )

    def payouts(
        self, symbol: str, start: date, end: date
    ) -> tuple[list[Dividend], list[ShareSplit]] | None:
        """From the same rows as the prices: ``divCash`` is dated the ex-date, and
        ``splitFactor`` is 1 on an ordinary day."""
        params = {"startDate": start.isoformat(), "endDate": end.isoformat()}
        body = self._prices(symbol, params)
        if body is None:
            return None
        dividends, splits = [], []
        for raw in body:
            day, _, split = _row(raw)
            paid = raw.get("divCash")
            if isinstance(paid, int | Decimal) and not isinstance(paid, bool) and paid > 0:
                dividends.append(Dividend(ex_date=day, amount=Decimal(paid)))
            if split is not None and split != 1:
                splits.append(ShareSplit(ex_date=day, old_shares=1, new_shares=split))
        return dividends, splits

    def _rows(
        self, symbol: str, params: dict[str, str]
    ) -> list[tuple[date, Decimal, Decimal | None]] | None:
        body = self._prices(symbol, params)
        return None if body is None else sorted((_row(raw) for raw in body), key=lambda r: r[0])

    def _prices(self, symbol: str, params: dict[str, str]) -> list | None:
        body = self._ask(symbol, "/prices", params)
        if body is not None and not isinstance(body, list):
            raise MarketDataError("Tiingo answered something that is not a price list")
        return body

    def _ask(self, symbol: str, what: str, params: dict[str, str]) -> object | None:
        """The answer as it came, or None when Tiingo does not carry the symbol."""
        if not SYMBOL.match(symbol):
            return None
        # Tiingo writes a share class with a dash: BRK-B, where a broker's file says BRK.B.
        ticker = quote(symbol.replace(".", "-"), safe="")
        try:
            response = self._client.get(f"/tiingo/daily/{ticker}{what}", params=params)
        except httpx.HTTPError as exc:
            raise SourceStopped(f"Tiingo could not be reached ({type(exc).__name__})") from exc
        if response.status_code == 404:
            return None
        if response.status_code in (401, 403):
            raise SourceStopped(f"Tiingo refused the token in {TOKEN_VARIABLE}")
        if response.status_code == 429:
            raise SourceStopped("Tiingo's request limit is used up for now")
        if response.status_code >= 400:
            raise MarketDataError(f"Tiingo answered {response.status_code}")
        try:
            # Straight to Decimal. response.json() would read every price as a float first.
            body = json.loads(response.text, parse_float=Decimal, parse_constant=_refuse)
        except ValueError as exc:
            raise MarketDataError("Tiingo answered something that is not a price list") from exc
        if isinstance(body, dict) and "detail" in body:
            detail = str(body["detail"]).lower()
            if "not found" in detail:
                return None
            if "limit" in detail or "allocation" in detail:
                raise SourceStopped("Tiingo's request limit is used up for now")
            raise MarketDataError("Tiingo answered something that is not a price list")
        if body is None:
            raise MarketDataError("Tiingo answered something that is not a price list")
        return body


def _refuse(name: str) -> None:
    raise ValueError(f"{name} is not a price")


def _words(value: object) -> str | None:
    return value.strip() or None if isinstance(value, str) else None


def _day_or_none(value: object) -> date | None:
    try:
        return date.fromisoformat(str(value)[:10])
    except ValueError:
        return None


def _row(raw: object) -> tuple[date, Decimal, Decimal | None]:
    """One day. A row that cannot be read fails the answer: a skipped newest day would pass off an
    older price as the latest."""
    malformed = MarketDataError("Tiingo sent a price that could not be read")
    if not isinstance(raw, dict):
        raise malformed
    price = raw.get("close")
    if isinstance(price, bool) or not isinstance(price, int | Decimal) or price <= 0:
        raise malformed
    try:
        day = date.fromisoformat(str(raw.get("date"))[:10])
    except ValueError as exc:
        raise malformed from exc
    split = raw.get("splitFactor")
    known = isinstance(split, int | Decimal) and not isinstance(split, bool) and split > 0
    return day, Decimal(price), Decimal(split) if known else None


class FakeCloses:
    """Closing prices for a stack with no vendor, dated the last weekday before today."""

    name = "fake"
    label = "the stand-in"

    def latest(self, symbol: str) -> Quote | None:
        if symbol in FakeProvider.UNPRICED:
            return None
        day = datetime.now(NEW_YORK).date() - timedelta(days=1)
        while day.weekday() >= 5:
            day -= timedelta(days=1)
        price, previous = FakeProvider.price_of(symbol)
        return Quote(
            symbol=symbol,
            price=price,
            previous_close=previous,
            as_of=close_moment(day),
            close_date=day,
            source=self.name,
        )

    def closes(self, symbol: str, start: date, end: date) -> list[DailyClose] | None:
        if symbol in FakeProvider.UNPRICED:
            return None
        return FakeProvider.closes_of(symbol, start, end)

    def about(self, symbol: str) -> SymbolAbout | None:
        if symbol in FakeProvider.UNPRICED:
            return None
        return SymbolAbout(
            symbol=symbol,
            outcome="found",
            source=self.name,
            name=f"{symbol} (made-up fund name)",
            description="A made-up fund, for a stack with no vendor.",
        )

    def payouts(
        self, symbol: str, start: date, end: date
    ) -> tuple[list[Dividend], list[ShareSplit]] | None:
        if symbol in FakeProvider.UNPRICED:
            return None
        return [Dividend(ex_date=end - timedelta(days=20), amount=Decimal("0.31"))], []


def second_source_from_env(environ: dict[str, str]) -> CloseSource | None:
    """Tiingo when there is a token. A fake stack gets fake closes and never calls a vendor,
    whatever else is set."""
    if environ.get(PROVIDER_VARIABLE, "none").strip().lower() == "fake":
        return FakeCloses()
    token = environ.get(TOKEN_VARIABLE, "").strip()
    return TiingoCloses(token, environ.get("TIINGO_URL") or TIINGO_URL) if token else None


def describe_second_source(second: CloseSource | None, primary_on: bool) -> str:
    if second is None:
        return (
            "Mutual funds are not priced. Set TIINGO_API_TOKEN to price them at each day's close."
        )
    if second.name == "fake":
        return "Mutual funds get made-up closing prices here, labelled fake."
    if not primary_on:
        return (
            f"{second.label} is set up for mutual funds. It is used once {PROVIDER_VARIABLE} is on."
        )
    return f"Mutual funds are priced by {second.label}, once a day at the close."


def quotes_with_fallback(
    provider: Provider, second: CloseSource | None, symbols: list[str], may_ask_second: list[str]
) -> tuple[list[Quote], list[str], list[str]]:
    """Quotes, warnings, and the symbols no source here carries.

    The primary is asked for everything in its one request. What it lacks, and the caller allows,
    goes to the second source. Nothing the second source does can lose a price the primary gave.
    With no second source the primary's answer is the only one there is, and its no is the no.

    Crypto pairs have an address of their own. The second source has none at the address used here,
    so the primary's no about a pair is final whatever ``may_ask_second`` says. Trouble there is a
    warning and costs the shares nothing.
    """
    began = clock.monotonic()
    pairs = [s for s in clean_symbols(symbols) if is_crypto(s)]
    symbols = [s for s in clean_symbols(symbols) if not is_crypto(s)]
    quotes, warnings = provider.quotes(symbols)
    if pairs:
        left = SECONDS_FOR_PRIMARY - (clock.monotonic() - began)
        coins, coin_warnings, no_such_pair = _crypto(provider, pairs, left)
    else:
        coins, coin_warnings, no_such_pair = [], [], []
    answered = {q.symbol for q in quotes}
    allowed = set(clean_symbols(may_ask_second))
    missing = [s for s in symbols if s not in answered and s in allowed]
    # The primary's "no quote" about a symbol that is about to be asked elsewhere is not news.
    warnings = [w for w in warnings if w.split(":", 1)[0] not in missing] + coin_warnings
    quotes = quotes + coins

    if second is None:
        return quotes, warnings + [_nobody(s) for s in missing], no_such_pair + missing

    not_carried: list[str] = no_such_pair
    started = clock.monotonic()
    for i, symbol in enumerate(missing):
        if clock.monotonic() - started > SECONDS_FOR_ALL:
            warnings.append(f"{second.label} was slow, so {_left(missing[i:])} will be asked later")
            break
        try:
            quote_ = second.latest(symbol)
        except SourceStopped as exc:
            warnings.append(f"{exc}, so {_left(missing[i:])} will be asked again later")
            break
        except MarketDataError as exc:
            warnings.append(f"{symbol}: {exc}")
            continue
        if quote_ is None:
            not_carried.append(symbol)
            warnings.append(_nobody(symbol))
        else:
            quotes.append(quote_)
    return quotes, warnings, not_carried


def _crypto(
    provider: Provider, pairs: list[str], seconds: float
) -> tuple[list[Quote], list[str], list[str]]:
    try:
        quotes, warnings, absent = provider.crypto_quotes(pairs, seconds)
    except MarketDataError as exc:
        what = pairs[0] if len(pairs) == 1 else f"{len(pairs)} crypto pairs"
        return [], [f"{what} could not be asked about, and will be next time: {exc}"], []
    return quotes, warnings + [_nobody(pair) for pair in absent], absent


def _nobody(symbol: str) -> str:
    return f"{symbol}: no price source carries this"


def _left(symbols: list[str]) -> str:
    return symbols[0] if len(symbols) == 1 else f"{len(symbols)} symbols"


def daily_closes(
    provider: Provider,
    second: CloseSource | None,
    symbol: str,
    start: date,
    end: date,
    may_ask_second: bool = True,
) -> ClosesResponse:
    """Daily closes for one symbol: the primary first, the second for the days it lacks.

    A thinly traded share has days with no trade on the primary's feed, and a mutual fund has
    nothing but such days. Either way the days are compared with the days the market was open, so
    a partial answer says which are missing and is never taken for a whole one. What the primary
    had is kept whatever happens after it.

    Crypto trades every day, so every day is one it should have. The second source has none at the
    address used here, and a request that can only be refused is not spent.
    """
    # Today has no close until it is over, so its absence is not a gap.
    last = min(end, datetime.now(NEW_YORK).date() - timedelta(days=1))
    if is_crypto(symbol):
        second = None
        wanted = [start + timedelta(days=i) for i in range((last - start).days + 1)]
    else:
        wanted = trading_days(start, last)
    have: dict[date, DailyClose] = {}

    def answer(outcome: str, asked: bool = False, detail: str | None = None) -> ClosesResponse:
        closes = [have[day] for day in sorted(have)]
        names = dict.fromkeys(c.source for c in closes if c.source)
        return ClosesResponse(
            symbol=symbol,
            source=" and ".join(names) or None,
            closes=closes,
            outcome=outcome,
            missing=[day for day in wanted if day not in have],
            second_asked=asked,
            detail=detail,
        )

    try:
        first = provider.closes(symbol, start, end)
    except MarketDataError as exc:
        return answer("could_not_ask", detail=str(exc))
    have = {c.date: c for c in first or []}
    if have and all(day in have for day in wanted):
        return answer("found")
    if second is None:
        return answer("found" if have else "not_carried" if first is None else "nothing_in_range")
    if not may_ask_second:
        return answer("could_not_ask", detail=f"{second.label} has no requests to spare right now")

    try:
        more = second.closes(symbol, start, end)
    except MarketDataError as exc:
        return answer("could_not_ask", asked=True, detail=str(exc))
    for close in more or []:
        mine = have.setdefault(close.date, close)
        if close.split_factor is not None:
            # The second source states its splits and the primary's are read from two prices, so
            # one split is never counted on two days.
            have[close.date] = mine.model_copy(update={"split_factor": close.split_factor})
    if have:
        return answer("found", asked=True)
    # An empty answer from the primary is only silence: it says the same of a fund it never had.
    return answer("not_carried" if more is None else "nothing_in_range", asked=True)
