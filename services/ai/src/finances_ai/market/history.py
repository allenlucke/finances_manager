"""Price history for studies and backtests (D-19).

``provider.bars`` returns a list, on whichever feed live quotes use. Neither suits a study. Years
of bars should not sit in memory, and the free plan's IEX feed has almost no trades outside regular
hours, so a rule about after-hours trading would find nothing and look like a rule that never
fires. This asks Alpaca for the consolidated ``sip`` feed whatever ``ALPACA_FEED`` says. The free
plan has it for everything but the last 15 minutes, and a day is asked for only once its evening is
over, so those minutes never are.

An ordinary backtest reads the same history (``backtest_bars``). The IEX feed's begins years later
and holds a fraction of the trading. Live quotes and live strategies stay on the configured feed.

Bars come adjusted for splits, dividends and spin-offs (``adjustment=all``). An overnight move
across a split is then a move and not a halving, and a holding is paid its dividends, on both
sides of every comparison.
"""

from __future__ import annotations

import random
import time as clock
from collections.abc import Callable, Iterator
from dataclasses import dataclass, field
from datetime import UTC, date, datetime, time, timedelta
from decimal import Decimal
from typing import Protocol

import httpx

from finances_ai.market.provider import (
    TIMEFRAME_MINUTES,
    AlpacaProvider,
    FakeProvider,
    MarketDataError,
    Provider,
)
from finances_ai.market.sessions import CLOSE_MINUTE, OPEN_MINUTE, close_minute, moment
from finances_ai.market.strategies import NEW_YORK
from finances_ai.market.trading_days import is_trading_day, trading_days
from finances_ai.models import Bar

SPACING = {"1Min": 1, "5Min": 5, "15Min": 15}
PRE_MARKET_MINUTE = 4 * 60
EVENING_MINUTES = 4 * 60
CENT = Decimal("0.01")
# One symbol's budget. The API waits ten minutes for a study, so this gives up first, with a
# sentence, instead of being cut off without one.
SECONDS_PER_SYMBOL = 480.0
# The API waits two minutes for a backtest, and the last request may take 30 seconds.
SECONDS_PER_BACKTEST = 85.0
LONGEST_WAIT = 60.0
TRIES = 4


class History(Protocol):
    name: str
    requests: int
    # Bars that came without a usable price, and were left out.
    unreadable: int

    def pages(self, symbol: str, timeframe: str, start: date, end: date) -> Iterator[list[Bar]]:
        """Bars from 4:00 am to 8:00 pm New York time, oldest first, a page at a time. A ``1Day``
        bar is the regular session's alone, stamped at midnight."""


def last_finished_day(now: datetime) -> date:
    """The newest day whose evening is over, and old enough for the free plan to serve."""
    local = now.astimezone(NEW_YORK)
    over = local.time() >= time(20, 16)
    return local.date() if over else local.date() - timedelta(days=1)


class FakeHistory:
    """A deterministic walk with extended hours, for tests and a stack with no vendor.

    Walked by the minute and gathered into the length asked for, so 1-minute and 15-minute bars
    of the same days agree. A day's moves depend on the symbol and the date alone. Holidays are
    not known here, as in the provider this stands beside; half days are.
    """

    def __init__(self, provider: FakeProvider) -> None:
        self.name = provider.name
        self.requests = 0
        self.unreadable = 0
        self._provider = provider

    def pages(self, symbol: str, timeframe: str, start: date, end: date) -> Iterator[list[Bar]]:
        price = float(self._provider.price_of(symbol)[0])
        if timeframe == "1Day":
            yield self._daily(symbol, start, end, price)
            return
        spacing = SPACING[timeframe]
        day = start
        while day <= end:
            if day.weekday() < 5:
                bars, price = self._day(symbol, day, spacing, price)
                yield bars
            day += timedelta(days=1)

    @staticmethod
    def _daily(symbol: str, start: date, end: date, price: float) -> list[Bar]:
        """One bar a day, stamped at midnight as the vendor's are. A walk of its own: ten years of
        the walk by the minute, for each of fifty symbols, takes minutes."""
        out = []
        for day in trading_days(start, end):
            rng = random.Random(f"{symbol}:{day.isoformat()}:daily")
            opened = max(0.5, price * (1 + rng.gauss(0, 0.005)))
            price = max(0.5, opened * (1 + rng.gauss(0, 0.012)))
            high = max(opened, price) * (1 + abs(rng.gauss(0, 0.004)))
            low = min(opened, price) * (1 - abs(rng.gauss(0, 0.004)))
            o, h, lo, c = (
                Decimal(str(round(v, 2))).quantize(CENT) for v in (opened, high, low, price)
            )
            stamp = datetime.combine(day, time.min, NEW_YORK).astimezone(UTC)
            out.append(Bar(ts=stamp, open=o, high=h, low=lo, close=c, volume=1_000_000))
        return out

    @staticmethod
    def _day(symbol: str, day: date, spacing: int, price: float) -> tuple[list[Bar], float]:
        rng = random.Random(f"{symbol}:{day.isoformat()}:extended")
        closes_at = close_minute(day)
        out: list[Bar] = []
        for start in range(PRE_MARKET_MINUTE, closes_at + EVENING_MINUTES, spacing):
            opened = high = low = price
            for minute in range(start, start + spacing):
                regular = OPEN_MINUTE <= minute < closes_at
                price = max(0.5, price * (1 + rng.gauss(0, 0.0009 if regular else 0.0003)))
                high, low = max(high, price), min(low, price)
            o, h, lo, c = (
                Decimal(str(round(v, 2))).quantize(CENT) for v in (opened, high, low, price)
            )
            # Not drawn from the walk: a draw per bar would make its path depend on their length.
            volume = 1_000 * spacing
            stamp = moment(day, start).astimezone(UTC)
            out.append(Bar(ts=stamp, open=o, high=h, low=lo, close=c, volume=volume))
        return out, price


class AlpacaHistory:
    """``GET /v2/stocks/{symbol}/bars`` on the ``sip`` feed, one page held at a time.

    A rate limit is waited out, and a page that fails is asked for again a few times. When it
    still fails the message says how far the study got, because "Alpaca answered 503" on the
    fourteenth page of twenty is a different thing from a wrong key.
    """

    def __init__(
        self,
        provider: AlpacaProvider,
        sleep: Callable[[float], None] = clock.sleep,
        elapsed: Callable[[], float] = clock.monotonic,
        now: Callable[[], datetime] = lambda: datetime.now(UTC),
        seconds: float = SECONDS_PER_SYMBOL,
        advice: str = "Ask for fewer years, or for 15Min bars",
        together: bool = False,
    ) -> None:
        """``together``: every symbol read shares one budget of ``seconds``, because one answer
        needs them all."""
        self.name = provider.name
        self.requests = 0
        self.unreadable = 0
        self._seconds = seconds
        self._advice = advice
        self._together = together
        self._deadline: float | None = None
        self._provider = provider
        self._sleep = sleep
        self._elapsed = elapsed
        self.now = now

    def pages(self, symbol: str, timeframe: str, start: date, end: date) -> Iterator[list[Bar]]:
        end = min(end, last_finished_day(self.now()))
        if end < start:
            return
        params: dict[str, str | int] = {
            "timeframe": timeframe,
            "start": self._wire(datetime.combine(start, time.min, NEW_YORK)),
            "end": self._wire(moment(end, CLOSE_MINUTE + EVENING_MINUTES)),
            "limit": 10_000,
            "adjustment": "all",
            "feed": "sip",
            "sort": "asc",
        }
        if self._deadline is None or not self._together:
            self._deadline = self._elapsed() + self._seconds
        deadline = self._deadline
        reached: datetime | None = None
        while True:
            body = self._page(symbol, params, deadline, reached)
            rows = body.get("bars") or []
            bars = [b for raw in rows if (b := AlpacaProvider._bar(raw))]
            self.unreadable += len(rows) - len(bars)
            if bars:
                reached = bars[-1].ts
                yield bars
            token = body.get("next_page_token")
            if not token:
                return
            if token == params.get("page_token"):
                raise MarketDataError(f"Alpaca kept sending the same page{self._far(reached)}")
            params["page_token"] = token

    def _page(self, symbol: str, params: dict, deadline: float, reached: datetime | None) -> dict:
        failures = 0
        while True:
            if self._elapsed() > deadline:
                raise self._too_long(reached)
            self.requests += 1
            wait = 2.0
            try:
                response = self._provider._client.get(
                    f"/v2/stocks/{symbol}/bars", params=params, timeout=30.0
                )
            except httpx.HTTPError as exc:
                trouble = f"Alpaca could not be reached ({type(exc).__name__})"
            else:
                if response.status_code == 200:
                    return self._read(response, reached)
                if response.status_code == 429:
                    # Not a failure: the plan allows so many requests a minute, and the minute
                    # passes. The deadline is what bounds this.
                    pause = self._until_reset(response)
                    if self._elapsed() + pause > deadline:
                        raise self._too_long(reached)
                    self._sleep(pause)
                    continue
                if AlpacaProvider._invalid(response, [symbol]):
                    return {}
                trouble = f"Alpaca answered {response.status_code}{self._said(response)}"
                if response.status_code < 500:
                    raise MarketDataError(f"{trouble}{self._far(reached)}")
            failures += 1
            if failures >= TRIES:
                raise MarketDataError(f"{trouble}, {TRIES} times running{self._far(reached)}")
            self._sleep(wait * failures)

    def _too_long(self, reached: datetime | None) -> MarketDataError:
        limit = (
            f"{self._seconds / 60:.0f} minutes"
            if self._seconds >= 120
            else f"{self._seconds:.0f} seconds"
        )
        return MarketDataError(
            f"Reading the bars took longer than {limit}, so it was stopped{self._far(reached)}. "
            f"{self._advice}"
        )

    def _read(self, response: httpx.Response, reached: datetime | None) -> dict:
        try:
            body = response.json()
        except ValueError:
            body = None
        if not isinstance(body, dict):
            raise MarketDataError(
                f"Alpaca answered something that is not a bar list{self._far(reached)}"
            )
        return body

    def _until_reset(self, response: httpx.Response) -> float:
        try:
            reset = float(response.headers.get("X-RateLimit-Reset", ""))
        except ValueError:
            return 15.0
        return min(max(reset - self.now().timestamp(), 1.0), LONGEST_WAIT)

    @staticmethod
    def _said(response: httpx.Response) -> str:
        """The vendor's own reason, when it gave one: a plan's limits are explained there."""
        try:
            message = response.json().get("message")
        except (ValueError, AttributeError):
            message = None
        return f" ({message[:200]})" if isinstance(message, str) and message else ""

    @staticmethod
    def _far(reached: datetime | None) -> str:
        if reached is None:
            return " before any bars came"
        day = reached.astimezone(NEW_YORK)
        return f" after reading as far as {day:%b} {day.day}, {day.year}"

    @staticmethod
    def _wire(at: datetime) -> str:
        return at.astimezone(UTC).isoformat().replace("+00:00", "Z")


def history_for(provider: Provider, together: bool = False) -> History:
    if isinstance(provider, AlpacaProvider):
        if together:
            return AlpacaHistory(provider, advice="Ask for fewer years", together=True)
        return AlpacaHistory(provider)
    if isinstance(provider, FakeProvider):
        return FakeHistory(provider)
    raise MarketDataError(f"The {provider.name} provider has no extended-hours history")


# --- an ordinary backtest ------------------------------------------------------------------------


@dataclass
class BacktestBars:
    """The bars a backtest runs on, and what a person should know about them."""

    bars: list[Bar]
    notes: list[str] = field(default_factory=list)


def backtest_bars(
    provider: Provider,
    symbol: str,
    timeframe: str,
    start: date,
    end: date,
    history: AlpacaHistory | None = None,
) -> BacktestBars:
    """One symbol's bars for the days asked for, oldest first. ``history`` is for tests."""
    if not isinstance(provider, AlpacaProvider):
        bars = provider.bars(
            symbol,
            timeframe,
            datetime.combine(start, time.min, UTC),
            datetime.combine(end, time.max, UTC),
        )
        return BacktestBars(bars, cut_short(bars, start, end))

    history = history or AlpacaHistory(
        provider, seconds=SECONDS_PER_BACKTEST, advice="Ask for fewer years, or for longer bars"
    )
    bars = [bar for page in history.pages(symbol, timeframe, start, end) for bar in page]
    minutes = TIMEFRAME_MINUTES[timeframe]
    if minutes is not None:
        bars = [bar for bar in bars if _in_session(bar, minutes)]
    notes = cut_short(bars, start, end)
    if end > (finished := last_finished_day(history.now())) and is_trading_day(
        finished + timedelta(days=1)
    ):
        notes.append("A day is tested only once its evening is over, so today is left out.")
    notes += left_out(history)
    notes.append(
        "Prices are from all US exchanges, adjusted for splits, dividends and spin-offs. So "
        "dividends are counted for the strategy and for buy and hold alike, and an old price is "
        "not what a share sold for that day."
    )
    if minutes is not None:
        notes.append("Only bars from regular trading hours are used.")
    if provider.feed != "sip":
        notes.append(
            f"Switched on live, this rule reads the smaller {provider.feed.upper()} feed, so its "
            "signals can differ from these."
        )
    return BacktestBars(bars, notes)


def left_out(history: History) -> list[str]:
    n = history.unreadable
    if n == 0:
        return []
    if n == 1:
        return ["1 bar had no usable price and was left out."]
    return [f"{n} bars had no usable price and were left out."]


def _in_session(bar: Bar, minutes: int) -> bool:
    """Whether any of a bar is in the regular session. An hourly bar begins on the hour, so the one
    from 9:00 am is the one that holds the open."""
    local = bar.ts.astimezone(NEW_YORK)
    began = local.hour * 60 + local.minute
    return began + minutes > OPEN_MINUTE and began < close_minute(local.date())


def cut_short(bars: list[Bar], start: date, end: date) -> list[str]:
    """What to say when the prices do not reach both ends of the days asked for."""
    if not bars:
        return []
    first, last = (bar.ts.astimezone(NEW_YORK).date() for bar in (bars[0], bars[-1]))
    while start < first and not is_trading_day(start):
        start += timedelta(days=1)
    while end > last and not is_trading_day(end):
        end -= timedelta(days=1)
    notes = []
    if first > start:
        notes.append(f"Prices begin on {_said_day(first)}. Nothing before that was tested.")
    if last < end:
        notes.append(f"Prices end on {_said_day(last)}. Nothing after that was tested.")
    return notes


def _said_day(day: date) -> str:
    return f"{day:%b} {day.day}, {day.year}"
