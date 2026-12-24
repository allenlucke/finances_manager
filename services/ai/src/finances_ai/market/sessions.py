"""One trading day reduced to the handful of prices a study needs (D-19).

Ten years of extended-hours bars for one symbol is up to two million rows, and the two strategies
in ``studies.py`` look at about ten prices a day. So bars are read once, a day at a time, and each
day is reduced to a ``DayPrices`` and forgotten. Nothing is stored and memory stays small.

**The price at a time is the last trade before it.** "The 4:00 pm close" is the last trade before
4:00, "the 3:45 price" the last trade before 3:45, and so on, which is what a person watching the
screen would have seen. If nothing traded in the 15 minutes before that time there is no price at
that time, because an older one is not it. A *fill* is the opposite: the open of the first bar at
or after the time.

Every one of those times falls on a quarter hour, so 15-minute bars give the same prices as
1-minute bars for a fifteenth of the data. Bars are stamped at their start.

Bars arrive in UTC. The session is a New York one, and the clock is asked of ``zoneinfo`` for each
bar, so 9:30 is 9:30 on both sides of a daylight-saving change.
"""

from __future__ import annotations

from collections.abc import Iterable, Iterator
from dataclasses import dataclass
from datetime import date, datetime, time, timedelta
from decimal import Decimal

from finances_ai.market.strategies import NEW_YORK
from finances_ai.models import Bar

OPEN_MINUTE = 9 * 60 + 30
CLOSE_MINUTE = 16 * 60
EARLY_CLOSE_MINUTE = 13 * 60
# The first 15 minutes are the trade; the last 15 minutes and the last hour are read from the
# session's own close, so a half day moves them with it.
EXIT_MINUTE = OPEN_MINUTE + 15
STALE_MINUTES = 15
# Friday to Tuesday, or Thursday to Monday, is four days. More than that and days are missing.
LONGEST_NORMAL_GAP = timedelta(days=4)


def early_close(day: date) -> bool:
    """The three days US exchanges close at 1:00 pm: July 3, the day after Thanksgiving, and
    December 24, each only when it is not itself a holiday or a weekend.

    Worked out rather than read off the bars: trading goes on after 1:00 pm on a half day, in the
    extended session, so the bars look much the same as any other day's.
    """
    if (day.month, day.day) in ((7, 3), (12, 24)):
        # On a Friday the holiday itself is observed that day, and the market is shut.
        return day.weekday() <= 3
    first = date(day.year, 11, 1)
    fourth_thursday = first + timedelta(days=(3 - first.weekday()) % 7 + 21)
    return day == fourth_thursday + timedelta(days=1)


def close_minute(day: date) -> int:
    return EARLY_CLOSE_MINUTE if early_close(day) else CLOSE_MINUTE


def moment(day: date, minute: int) -> datetime:
    """A New York clock time on a day, as an aware moment."""
    return datetime.combine(day, time(minute // 60, minute % 60), NEW_YORK)


@dataclass(frozen=True)
class DayPrices:
    """What one regular session left behind. None is "not known", and is never read as "flat"."""

    day: date
    half_day: bool
    bars: int
    ts: datetime  # the session's close, for an equity curve
    first_open: Decimal  # the first regular trade, whenever it came
    first_ts: datetime
    last: Decimal  # the last regular trade, for marking a position; not always "the close"
    # Strategy 1
    open: Decimal | None  # the 9:30 bar's open; None when no bar starts at 9:30
    open_ts: datetime | None
    exit: Decimal | None  # the first open at or after 9:45
    exit_ts: datetime | None
    hour_before_close: Decimal | None
    close: Decimal | None
    evening: Decimal | None  # the last trade after the close, that day
    pre_market: Decimal | None  # the last trade before 9:30, that day
    # Strategy 2: as things stood 15 minutes before the close
    late: Decimal | None
    late_high: Decimal | None
    late_low: Decimal | None
    late_open: Decimal | None  # the first open from then on: where a decision made then fills
    late_open_ts: datetime | None


def reduce_day(day: date, bars: list[tuple[int, Bar]], spacing: int) -> DayPrices | None:
    """One New York day's bars, as (minute of the day, bar), oldest first.

    None when there was no regular session: a few stray prints on a holiday are not a trading day.
    """
    closes_at = close_minute(day)
    regular = [(m, b) for m, b in bars if OPEN_MINUTE <= m < closes_at]
    if not regular:
        return None

    def price_at(minute: int) -> Decimal | None:
        before = [(m, b) for m, b in regular if m < minute]
        if not before or before[-1][0] < minute - STALE_MINUTES:
            return None
        return before[-1][1].close

    def first_from(minute: int) -> Bar | None:
        return next((b for m, b in regular if m >= minute), None)

    opening = regular[0][1] if regular[0][0] == OPEN_MINUTE else None
    exit_bar = first_from(EXIT_MINUTE)
    late_minute = closes_at - 15
    late_bar = first_from(late_minute)
    seen = [(m, b) for m, b in regular if m < late_minute]
    whole = opening is not None and all(
        later - earlier - spacing < STALE_MINUTES
        for (earlier, _), (later, _) in zip(seen, seen[1:], strict=False)
    )
    late = price_at(late_minute) if whole else None
    evening = [b for m, b in bars if m >= closes_at]
    pre_market = [b for m, b in bars if m < OPEN_MINUTE]
    return DayPrices(
        day=day,
        half_day=closes_at != CLOSE_MINUTE,
        bars=len(bars),
        ts=moment(day, closes_at),
        first_open=regular[0][1].open,
        first_ts=regular[0][1].ts,
        last=regular[-1][1].close,
        open=opening.open if opening else None,
        open_ts=opening.ts if opening else None,
        exit=exit_bar.open if exit_bar else None,
        exit_ts=exit_bar.ts if exit_bar else None,
        hour_before_close=price_at(closes_at - 60),
        close=price_at(closes_at),
        evening=evening[-1].close if evening else None,
        pre_market=pre_market[-1].close if pre_market else None,
        late=late,
        late_high=max(b.high for _, b in seen) if late is not None else None,
        late_low=min(b.low for _, b in seen) if late is not None else None,
        late_open=late_bar.open if late_bar else None,
        late_open_ts=late_bar.ts if late_bar else None,
    )


def reduce_days(pages: Iterable[list[Bar]], spacing: int) -> Iterator[DayPrices]:
    """Bars in, days out, holding one day at a time. ``spacing`` is the bars' length in minutes."""
    current: date | None = None
    held: list[tuple[int, Bar]] = []
    for page in pages:
        for bar in page:
            local = bar.ts.astimezone(NEW_YORK)
            day = local.date()
            if day != current:
                if current is not None and (reduced := reduce_day(current, held, spacing)):
                    yield reduced
                current, held = day, []
            held.append((local.hour * 60 + local.minute, bar))
    if current is not None and (reduced := reduce_day(current, held, spacing)):
        yield reduced
