"""Hand-built days for the study tests: 15-minute bars from a few named prices."""

from datetime import UTC, date, datetime, time, timedelta
from decimal import Decimal
from zoneinfo import ZoneInfo

from finances_ai.models import BacktestRequest, Bar

NEW_YORK = ZoneInfo("America/New_York")
MON, TUE, WED = date(2026, 9, 21), date(2026, 9, 22), date(2026, 9, 23)


def bar(day, clock, open_, close=None, high=None, low=None):
    """One bar stamped at a New York clock time, sent in UTC as a provider sends it."""
    hour, minute = map(int, clock.split(":"))
    o = Decimal(str(open_))
    c = o if close is None else Decimal(str(close))
    return Bar(
        ts=datetime.combine(day, time(hour, minute), NEW_YORK).astimezone(UTC),
        open=o,
        high=max(o, c) if high is None else Decimal(str(high)),
        low=min(o, c) if low is None else Decimal(str(low)),
        close=c,
    )


def session(
    day, open_, at_945=None, at_3pm=None, close=None, *, pre=None, evening=None, ends="16:00"
):
    """A whole session of 15-minute bars that is flat except where a price is named.

    The 9:30 bar runs from ``open_`` to ``at_945``, the 2:45 bar (an hour and a quarter before the
    end) ends at ``at_3pm``, and the last bar ends at ``close``. ``pre`` and ``evening`` are single
    trades at 9:15 am and an hour after the end.
    """
    at_945 = open_ if at_945 is None else at_945
    at_3pm = at_945 if at_3pm is None else at_3pm
    close = at_3pm if close is None else close
    end = datetime.combine(day, time(*map(int, ends.split(":"))))
    at = datetime.combine(day, time(9, 30))
    out = [] if pre is None else [bar(day, "9:15", pre)]
    price = open_
    while at < end:
        following = price
        if at.time() == time(9, 30):
            following = at_945
        elif at == end - timedelta(minutes=75):
            following = at_3pm
        elif at == end - timedelta(minutes=15):
            following = close
        out.append(bar(day, f"{at:%H:%M}", price, following))
        price = following
        at += timedelta(minutes=15)
    if evening is not None:
        out.append(bar(day, f"{end + timedelta(hours=1):%H:%M}", evening))
    return out


class HandBuilt:
    """A history that serves the bars it was given, one day to a page."""

    def __init__(self, *days, name="alpaca"):
        self.name = name
        self.requests = 0
        self.unreadable = 0
        self._days = days

    def pages(self, symbol, timeframe, start, end):
        for day in self._days:
            self.requests += 1
            yield day


def request(strategy="close_overnight_agree", **overrides) -> BacktestRequest:
    fields = {
        "strategy": strategy,
        "symbol": "SPY",
        "timeframe": "15Min",
        "start": MON,
        "end": WED,
        "initial_cash": Decimal("1000"),
        "slippage_bps": Decimal("10"),
        "commission_per_order": Decimal("1"),
        "out_of_sample_fraction": Decimal("0"),
    }
    fields.update(overrides)
    return BacktestRequest(**fields)


def daily(day, open_, close=None):
    """One day as the vendor sends a daily bar: stamped at midnight in New York."""
    return bar(day, "00:00", open_, close)


class Market:
    """Many symbols' daily bars, each handed over when it is asked for by name."""

    def __init__(self, bars: dict, name="alpaca"):
        self.name = name
        self.requests = 0
        self.unreadable = 0
        self.bars = bars

    def pages(self, symbol, timeframe, start, end):
        assert timeframe == "1Day"
        self.requests += 1
        yield self.bars.get(symbol, [])
