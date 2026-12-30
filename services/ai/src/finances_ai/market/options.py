"""One share's options after a session, reduced to a summary (M13e).

Two of Alpaca's addresses, each sent the ticker and dates and nothing about who holds it:

  snapshots      GET {data host}/v1beta1/options/snapshots/{symbol}
  open interest  GET {trading host}/v2/options/contracts

Always the ``indicative`` feed: the free plan refuses the real one. Its quotes are estimates and its
trades are 15 minutes late, so everything here is an estimate and is said to be one.

A contract's ``dailyBar`` is the last day it traded, which for most contracts is not the day asked
about. Only a bar of that day is that day's volume, and only a quote of that day is a price. So a
day can be read from when its evening is over until the next session opens, and not after.
"""

from __future__ import annotations

import json
from collections.abc import Callable
from datetime import UTC, date, datetime, timedelta
from decimal import Decimal, InvalidOperation
from time import monotonic
from urllib.parse import quote

import httpx

from finances_ai.market.official import closed_day
from finances_ai.market.profile import ALPACA_ASSETS_URL
from finances_ai.market.provider import (
    ALPACA_DATA_URL,
    NEW_YORK,
    PROVIDER_VARIABLE,
    SESSION_OPEN,
    AlpacaProvider,
    MarketDataError,
    MarketDataUnavailable,
)
from finances_ai.market.trading_days import is_trading_day
from finances_ai.occ import Contract, contract_name, parse_contract
from finances_ai.option_models import OptionQuote
from finances_ai.symbol_models import (
    LargeContract,
    OptionExpiration,
    SkippedExpiration,
    SymbolOptions,
)

FEED = "indicative"
DAYS_AHEAD = 45
PAGE = 1000
MOST_PAGES = 15
# With 7 seconds for the last request, a whole reading stays inside the 30 the API waits.
SECONDS_TO_ASK = 20.0
SECONDS_FOR_ONE = 7.0

# A bid and an ask further apart than this share of their midpoint say little about a price.
WIDEST = Decimal("0.25")
# Further from the share's price than this, a strike is not "at the money".
FURTHEST_STRIKE = Decimal("0.10")
LARGE_VOLUME = 500
LARGE_TIMES_OPEN = 5
MOST_LARGE = 5


class OptionsOff(RuntimeError):
    """No source of options is set up, so nothing is asked. Its words say why."""


class _NothingListed(RuntimeError):
    """The source answered, and does not know the symbol."""


class AlpacaOptions:
    name = "alpaca"

    def __init__(
        self,
        key: str,
        secret: str,
        data_url: str = ALPACA_DATA_URL,
        contracts_url: str = ALPACA_ASSETS_URL,
        feed: str = FEED,
        now: Callable[[], datetime] = lambda: datetime.now(UTC),
        page: int = PAGE,
    ) -> None:
        self._data_url = data_url
        self._contracts_url = contracts_url
        self._feed = feed
        self._now = now
        self._page = page
        self._client = httpx.Client(
            headers={"APCA-API-KEY-ID": key, "APCA-API-SECRET-KEY": secret},
            timeout=SECONDS_FOR_ONE,
        )

    def summary(self, symbol: str, day: date, price: Decimal) -> SymbolOptions:
        """What the options that expire in the next 45 days did on ``day``.

        ``price`` is what the share closed at that day. Those that expired on the day itself are
        left out: the source drops them once they are gone, so they would be in some days' totals
        and not in others'.
        """
        until = day + timedelta(days=DAYS_AHEAD)

        def answer(outcome: str, **more: object) -> SymbolOptions:
            return SymbolOptions(
                symbol=symbol,
                outcome=outcome,
                source=self.name,
                day=day,
                until=until,
                price=price,
                **more,
            )

        try:
            self._still_that_day(day)
            started = monotonic()
            dates = {
                "expiration_date_gte": (day + timedelta(days=1)).isoformat(),
                "expiration_date_lte": until.isoformat(),
                "limit": self._page,
            }
            snapshots, whole = self._snapshots(symbol, dates, started)
            if not snapshots:
                return answer("nothing_listed")
            interest, interest_whole = self._open_interest(symbol, dates, started)
        except _NothingListed:
            return answer("nothing_listed")
        except MarketDataError as exc:
            return answer("could_not_ask", detail=str(exc))

        contracts: dict[Contract, dict] = {}
        names: dict[Contract, str] = {}
        adjusted = 0
        for name, snapshot in snapshots.items():
            contract = parse_contract(name)
            if contract is None or not isinstance(snapshot, dict):
                return answer(
                    "could_not_ask", detail="Alpaca sent an option that could not be read"
                )
            if contract.root[-1].isdigit():
                # After a merger or an odd split a contract is for something other than 100 shares.
                adjusted += 1
                continue
            contracts[contract] = snapshot
            names[contract] = name
        if not contracts:
            return answer("nothing_listed")
        if not any(_day_of(s.get(part)) == day for s in contracts.values() for part in _DATED):
            return answer(
                "could_not_ask", detail=f"Alpaca has no option figures from {_said(day)} yet"
            )

        volume = {c: _volume(s, day) for c, s in contracts.items()}
        opened = {c: interest[n][0] for c, n in names.items() if n in interest}
        calls = sum(v for c, v in volume.items() if c.kind == "call")
        puts = sum(v for c, v in volume.items() if c.kind == "put")
        expirations, skipped = _straddles(contracts, day, price, whole)
        implied = _implied_volatility(contracts, price)
        notes = []
        if not whole or not interest_whole:
            notes.append(
                f"Only the first {MOST_PAGES * self._page:,} contracts were read, so the totals "
                "are not whole."
            )
        if adjusted:
            notes.append(
                f"{adjusted:,} contract{'s are' if adjusted > 1 else ' is'} left out, changed by "
                "a merger or a split of the share."
            )
        return answer(
            "found",
            contracts=len(contracts),
            whole=whole and interest_whole,
            expirations=expirations,
            skipped=skipped,
            call_volume=calls,
            put_volume=puts,
            put_call_ratio=(Decimal(puts) / calls).quantize(Decimal("0.0001")) if calls else None,
            call_open_interest=_total(opened, "call"),
            put_open_interest=_total(opened, "put"),
            open_interest_date=max(
                (interest[n][1] for n in names.values() if n in interest), default=None
            ),
            large=_large(volume, opened),
            implied_volatility=implied[0] if implied else None,
            implied_volatility_expires_on=implied[1] if implied else None,
            notes=notes,
        )

    def quote(self, symbol: str, kind: str, expires_on: date, strike: Decimal) -> OptionQuote:
        """What one contract's bid and ask are thought to be, for a limit being written (M13f)."""
        name = contract_name(symbol, expires_on, kind, strike)
        if name is None:
            return OptionQuote(symbol=symbol, outcome="no_quote")
        day = expires_on.isoformat()
        dates = {"expiration_date_gte": day, "expiration_date_lte": day, "limit": self._page}
        try:
            snapshots, _ = self._snapshots(symbol, dates, monotonic())
        except _NothingListed:
            return OptionQuote(symbol=name, outcome="no_quote")
        except MarketDataError as exc:
            return OptionQuote(symbol=name, outcome="could_not_ask", detail=str(exc))
        latest = (snapshots.get(name) or {}).get("latestQuote") or {}
        bid, ask = (
            price if price is not None and price > 0 else None
            for price in (_number(latest.get("bp")), _number(latest.get("ap")))
        )
        if bid is None and ask is None:
            return OptionQuote(symbol=name, outcome="no_quote")
        try:
            as_of = datetime.fromisoformat(str(latest.get("t")).replace("Z", "+00:00"))
        except ValueError:
            return OptionQuote(
                symbol=name, outcome="could_not_ask", detail="Alpaca sent a quote with no time"
            )
        return OptionQuote(symbol=name, outcome="found", bid=bid, ask=ask, as_of=as_of)

    def _still_that_day(self, day: date) -> None:
        now = self._now()
        local = now.astimezone(NEW_YORK)
        opened = (
            local.date() > day and is_trading_day(local.date()) and local.time() >= SESSION_OPEN
        )
        if closed_day(now) != day or opened:
            raise MarketDataError(f"Alpaca's option figures are not those of {_said(day)} now")

    def _snapshots(self, symbol: str, dates: dict, started: float) -> tuple[dict, bool]:
        """Every contract's day and quote, and whether that was all of them."""
        found: dict = {}
        url = f"{self._data_url}/v1beta1/options/snapshots/{quote(symbol, safe='')}"
        for body in self._pages(url, {"feed": self._feed, **dates}, symbol, started):
            rows = body.get("snapshots")
            if not isinstance(rows, dict):
                raise MarketDataError("Alpaca answered without a map of options")
            found.update(rows)
        return found, not body.get("next_page_token")

    def _open_interest(
        self, symbol: str, dates: dict, started: float
    ) -> tuple[dict[str, tuple[int, date]], bool]:
        """Contracts open, and as of which day, for each that has a figure."""
        found: dict[str, tuple[int, date]] = {}
        url = f"{self._contracts_url}/v2/options/contracts"
        for body in self._pages(url, {"underlying_symbols": symbol, **dates}, symbol, started):
            rows = body.get("option_contracts")
            if not isinstance(rows, list):
                raise MarketDataError("Alpaca answered without a list of option contracts")
            for row in rows:
                if not isinstance(row, dict) or row.get("open_interest") is None:
                    continue
                try:
                    as_of = date.fromisoformat(str(row.get("open_interest_date")))
                    found[str(row.get("symbol"))] = (int(str(row["open_interest"])), as_of)
                except ValueError as exc:
                    raise MarketDataError(
                        "Alpaca sent an open interest that could not be read"
                    ) from exc
        return found, not body.get("next_page_token")

    def _pages(self, url: str, params: dict, symbol: str, started: float):
        token = None
        for _ in range(MOST_PAGES):
            if monotonic() - started > SECONDS_TO_ASK:
                raise MarketDataError("Alpaca took too long to give the options")
            try:
                response = self._client.get(
                    url, params={**params, "page_token": token} if token else params
                )
            except httpx.HTTPError as exc:
                raise MarketDataError(
                    f"Alpaca could not be reached ({type(exc).__name__})"
                ) from exc
            body = _read(response, symbol)
            yield body
            token = body.get("next_page_token")
            if not token:
                return


# What a snapshot has with a day on it.
_DATED = ("dailyBar", "latestQuote")


def _read(response: httpx.Response, symbol: str) -> dict:
    if AlpacaProvider._invalid(response, [symbol]):
        raise _NothingListed
    try:
        body = json.loads(response.text, parse_float=Decimal)
    except ValueError:
        body = None
    if response.status_code == 401:
        raise MarketDataError("Alpaca refused the API key")
    if response.status_code == 429:
        raise MarketDataError("Alpaca's request limit is used up for now")
    if response.status_code >= 400:
        words = body.get("message") if isinstance(body, dict) else None
        why = f": {words.strip()}" if isinstance(words, str) and words.strip() else ""
        raise MarketDataError(f"Alpaca answered {response.status_code}{why}")
    if not isinstance(body, dict):
        raise MarketDataError("Alpaca answered something that could not be read")
    return body


def _day_of(part: object) -> date | None:
    """The New York day a bar or a quote is of. A daily bar is stamped at midnight there."""
    if not isinstance(part, dict):
        return None
    try:
        at = datetime.fromisoformat(str(part.get("t")).replace("Z", "+00:00"))
    except ValueError:
        return None
    return at.astimezone(NEW_YORK).date() if at.tzinfo else None


def _volume(snapshot: dict, day: date) -> int:
    bar = snapshot.get("dailyBar")
    if _day_of(bar) != day:
        return 0
    traded = _number(bar.get("v"))
    return int(traded) if traded is not None and traded > 0 else 0


def _number(value: object) -> Decimal | None:
    if isinstance(value, bool) or not isinstance(value, int | Decimal):
        return None
    try:
        number = Decimal(value)
    except InvalidOperation:
        return None
    return number if number.is_finite() else None


def _midpoint(snapshot: dict, day: date) -> Decimal | str:
    """Between the bid and the ask, or why there is nothing between them."""
    latest = snapshot.get("latestQuote")
    if _day_of(latest) != day:
        return "has no quote from that day"
    bid, ask = _number(latest.get("bp")), _number(latest.get("ap"))
    if not bid or not ask or bid < 0 or ask < 0:
        return "has a quote on one side only"
    middle = (bid + ask) / 2
    if ask < bid:
        return "has a bid above its ask"
    if (ask - bid) / middle > WIDEST:
        return "has a bid and an ask more than 25% apart"
    return middle


def _at_the_money(strikes: set[Decimal], price: Decimal) -> Decimal | None:
    """The nearest to the share's price, the lower of two that are as near."""
    nearest = min(strikes, key=lambda strike: (abs(strike - price), strike))
    return nearest if abs(nearest - price) <= price * FURTHEST_STRIKE else None


def _by_day(contracts: dict[Contract, dict]) -> dict[date, dict[tuple[Decimal, str], dict]]:
    days: dict[date, dict[tuple[Decimal, str], dict]] = {}
    for c, snapshot in contracts.items():
        days.setdefault(c.expires_on, {})[(c.strike, c.kind)] = snapshot
    return dict(sorted(days.items()))


def _straddles(
    contracts: dict[Contract, dict], day: date, price: Decimal, whole: bool
) -> tuple[list[OptionExpiration], list[SkippedExpiration]]:
    """What a call and a put at the money cost together, for each expiration that can say."""
    found, skipped = [], []
    days = _by_day(contracts)
    for expires_on, listed in days.items():

        def skip(why: str, expires_on: date = expires_on) -> None:
            skipped.append(SkippedExpiration(expires_on=expires_on, why=why))

        if not whole and expires_on == max(days):
            skip("not all of its contracts were read")
            continue
        strike = _at_the_money({s for s, _ in listed}, price)
        if strike is None:
            skip("it has no strike within 10% of the share's price")
            continue
        legs = []
        for kind in ("call", "put"):
            snapshot = listed.get((strike, kind))
            middle = "is not listed" if snapshot is None else _midpoint(snapshot, day)
            if isinstance(middle, str):
                skip(f"the {_plain(strike)} {kind} {middle}")
                break
            legs.append(middle)
        else:
            cost = legs[0] + legs[1]
            found.append(
                OptionExpiration(
                    expires_on=expires_on,
                    strike=strike,
                    straddle=cost,
                    move_pct=(cost / price * 100).quantize(Decimal("0.01")),
                )
            )
    return found, skipped


def _implied_volatility(
    contracts: dict[Contract, dict], price: Decimal
) -> tuple[Decimal, date] | None:
    """The source's own figure at the money for the nearest expiration: the call's, or else the
    put's. Never worked out here, and never another expiration's in its place."""
    expires_on, listed = next(iter(_by_day(contracts).items()))
    strike = _at_the_money({s for s, _ in listed}, price)
    for kind in ("call", "put"):
        given = _number(listed.get((strike, kind), {}).get("impliedVolatility"))
        if given is not None and given > 0:
            return given, expires_on
    return None


def _large(volume: dict[Contract, int], opened: dict[Contract, int]) -> list[LargeContract]:
    """One with no open interest on record is left out: it cannot be held against anything."""
    found = [
        LargeContract(
            kind=c.kind, strike=c.strike, expires_on=c.expires_on, volume=v, open_interest=opened[c]
        )
        for c, v in volume.items()
        if c in opened and v >= LARGE_VOLUME and v >= LARGE_TIMES_OPEN * opened[c]
    ]
    found.sort(key=lambda c: (-c.volume, c.expires_on, c.strike, c.kind))
    return found[:MOST_LARGE]


def _total(opened: dict[Contract, int], kind: str) -> int | None:
    """Null when nobody gave one, which is not none open."""
    return sum(n for c, n in opened.items() if c.kind == kind) if opened else None


def _plain(strike: Decimal) -> str:
    return f"{strike.normalize():f}"


def _said(day: date) -> str:
    return f"{day:%b} {day.day}, {day.year}"


def options_off(environ: dict[str, str]) -> str | None:
    """Why nothing can be asked, or None when it can."""
    choice = environ.get(PROVIDER_VARIABLE, "none").strip().lower()
    if choice in ("", "none", "off"):
        return f"The options watch is off. {MarketDataUnavailable()}"
    if choice == "fake":
        return "The options watch is off. The stand-in price source has no options."
    if not environ.get("ALPACA_API_KEY") or not environ.get("ALPACA_API_SECRET"):
        return "The options watch is off. Alpaca needs ALPACA_API_KEY and ALPACA_API_SECRET."
    return None


def options_from_env(environ: dict[str, str]) -> AlpacaOptions:
    off = options_off(environ)
    if off:
        raise OptionsOff(off)
    return AlpacaOptions(
        key=environ["ALPACA_API_KEY"],
        secret=environ["ALPACA_API_SECRET"],
        data_url=environ.get("ALPACA_DATA_URL", ALPACA_DATA_URL),
        contracts_url=environ.get("ALPACA_ASSETS_URL", ALPACA_ASSETS_URL),
    )


__all__ = [
    "AlpacaOptions",
    "Contract",
    "OptionsOff",
    "options_from_env",
    "options_off",
    "parse_contract",
]
