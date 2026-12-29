"""What a share officially closed at, once its day is over (D-18).

A live quote is the last trade on a small exchange's feed. After the bell each symbol then shows
the time of its own last trade there, at a price that can be a few cents from the official close.
Alpaca's daily bar on the consolidated ``sip`` feed is the regular session's alone and ends at that
close, so that is what is read here, and never the IEX bars ``provider.closes`` keeps for past
holdings.

The free plan has that feed for everything but the last 15 minutes. A day is asked for only once
its evening is over, as a study's is (``history.last_finished_day``): the documentation does not say
when a daily bar is final. Until then the last trade stands.

Every symbol goes in one request, and one more finds where a share split. The API asks once for a
day, and again in an hour for what was missing.
"""

from __future__ import annotations

from datetime import UTC, date, datetime, timedelta
from decimal import Decimal
from time import monotonic

import httpx

from finances_ai.market.history import EVENING_MINUTES, last_finished_day
from finances_ai.market.provider import (
    AlpacaProvider,
    FakeProvider,
    MarketDataError,
    Provider,
    _as_closes,
    _day_range,
    clean_symbols,
    is_crypto,
)
from finances_ai.market.sessions import CLOSE_MINUTE, close_minute, moment
from finances_ai.market.trading_days import is_trading_day
from finances_ai.models import DailyClose, OfficialClose, OfficialClosesResponse

# Holds two trading days across any holiday week, so one answer has the close and the one before it.
LOOKBACK = timedelta(days=14)
SECONDS_FOR_CLOSES = 12.0


def closed_day(now: datetime | None = None) -> date:
    """The newest trading day whose official close is out, by the calendar: nobody is asked."""
    day = last_finished_day(now or datetime.now(UTC))
    while not is_trading_day(day):
        day -= timedelta(days=1)
    return day


def official_closes(
    provider: Provider, symbols: list[str], now: datetime | None = None
) -> OfficialClosesResponse:
    """The last finished day's close for each share, with the close before it.

    A share with no bar that day is a warning. Trouble asking is an error and never a "does not have
    it". Crypto is left out: it has no closing bell.
    """
    day = closed_day(now)
    wanted = [s for s in clean_symbols(symbols) if not is_crypto(s)]
    if isinstance(provider, AlpacaProvider):
        found = _from_alpaca(provider, wanted, day)
    elif isinstance(provider, FakeProvider):
        found = {s: provider.closes(s, day - LOOKBACK, day) for s in wanted}
    else:
        found = {}

    closes, warnings = [], []
    for symbol in wanted:
        days = found.get(symbol) or []
        if not days or days[-1].date != day:
            warnings.append(
                f"{symbol}: no official close for {day:%b} {day.day}, {day.year} yet, so its last "
                "trade is shown"
            )
            continue
        closes.append(
            OfficialClose(
                symbol=symbol,
                close=days[-1].close,
                previous_close=_before(days),
                source=provider.name,
            )
        )
    return OfficialClosesResponse(
        day=day, as_of=moment(day, close_minute(day)), closes=closes, warnings=warnings
    )


def _before(days: list[DailyClose]) -> Decimal | None:
    """The close before. Across a split it is in different shares, and the move is not one."""
    if len(days) < 2 or days[-1].split_factor not in (None, Decimal(1)):
        return None
    return days[-2].close


def _from_alpaca(
    provider: AlpacaProvider, symbols: list[str], day: date
) -> dict[str, list[DailyClose]]:
    if not symbols:
        return {}
    started = monotonic()
    raw = _bars(provider, symbols, day, "raw", started)
    split = _bars(provider, list(raw), day, "split", started) if raw else {}
    return {s: _as_closes(raw[s], split.get(s, []), provider.name) for s in raw}


def _bars(
    provider: AlpacaProvider, symbols: list[str], day: date, adjustment: str, started: float
) -> dict:
    """``GET /v2/stocks/bars``: a list of daily bars for each symbol, all in one request."""
    start = _day_range(day - LOOKBACK, day)[0]
    # The end of the evening, over 15 minutes ago: the free plan refuses anything newer.
    end = moment(day, CLOSE_MINUTE + EVENING_MINUTES)

    def ask(asked: list[str]) -> httpx.Response:
        if monotonic() - started > SECONDS_FOR_CLOSES:
            raise MarketDataError("Alpaca took too long to give the official closes")
        try:
            return provider._client.get(
                "/v2/stocks/bars",
                params={
                    "symbols": ",".join(asked),
                    "timeframe": "1Day",
                    "start": start.astimezone(UTC).isoformat().replace("+00:00", "Z"),
                    "end": end.astimezone(UTC).isoformat().replace("+00:00", "Z"),
                    "limit": 10_000,
                    "adjustment": adjustment,
                    "feed": "sip",
                    "sort": "asc",
                },
            )
        except httpx.HTTPError as exc:
            raise MarketDataError(f"Alpaca could not be reached ({type(exc).__name__})") from exc

    def read(response: httpx.Response) -> dict:
        if response.status_code >= 400:
            raise MarketDataError(f"Alpaca answered {response.status_code} for the official closes")
        try:
            body = response.json()
        except ValueError:
            body = None
        rows = body.get("bars") if isinstance(body, dict) else None
        # Two hundred symbols for two weeks are a fifth of a page, so a second page is not an answer
        # to this question, and half of one would pass an older close off as the newest.
        if not isinstance(body, dict) or body.get("next_page_token"):
            raise MarketDataError("Alpaca answered something that is not a list of closes")
        return {
            symbol: [bar for one in bars or [] if (bar := AlpacaProvider._bar(one))]
            for symbol, bars in (rows or {}).items()
        }

    return provider._snapshots(symbols, ask, read)
