"""Which days the New York exchanges were open, so a missing price can be told from a closed market.

The rules are the exchange's own (Rule 7.2): nine fixed or floating holidays, and Juneteenth since
2022. One that falls on a Sunday is kept on the Monday, and on a Saturday on the Friday, except
that New Year's Day on a Saturday is not kept at all. Closures nobody could have calculated are
listed. A new one that is not listed reads as a missing price, which leaves an account unknown
there rather than wrong.
"""

from __future__ import annotations

from datetime import date, timedelta

_UNSCHEDULED = frozenset({date(2018, 12, 5), date(2025, 1, 9)})  # national days of mourning


def _nth(year: int, month: int, weekday: int, n: int) -> date:
    first = date(year, month, 1)
    return first + timedelta(days=(weekday - first.weekday()) % 7 + 7 * (n - 1))


def _good_friday(year: int) -> date:
    """Two days before Easter, by the anonymous Gregorian computation."""
    a, (b, c) = year % 19, divmod(year, 100)
    d, e = divmod(b, 4)
    g = (8 * b + 13) // 25
    h = (19 * a + b - d - g + 15) % 30
    i, k = divmod(c, 4)
    m = (32 + 2 * e + 2 * i - h - k) % 7
    n = (a + 11 * h + 22 * m) // 451
    month, day = divmod(h + m - 7 * n + 114, 31)
    return date(year, month, day + 1) - timedelta(days=2)


def _kept(day: date) -> date:
    return day + timedelta(days={5: -1, 6: 1}.get(day.weekday(), 0))


def holidays(year: int) -> frozenset[date]:
    new_year = date(year, 1, 1)
    memorial = date(year, 5, 31) - timedelta(days=date(year, 5, 31).weekday())
    days = {
        _nth(year, 1, 0, 3),  # Martin Luther King Jr. Day
        _nth(year, 2, 0, 3),  # Washington's Birthday
        _good_friday(year),
        memorial,
        _kept(date(year, 7, 4)),
        _nth(year, 9, 0, 1),  # Labor Day
        _nth(year, 11, 3, 4),  # Thanksgiving
        _kept(date(year, 12, 25)),
    }
    if new_year.weekday() != 5:
        days.add(_kept(new_year))
    if year >= 2022:
        days.add(_kept(date(year, 6, 19)))
    return frozenset(days)


def is_trading_day(day: date) -> bool:
    return day.weekday() < 5 and day not in _UNSCHEDULED and day not in holidays(day.year)


def trading_days(start: date, end: date) -> list[date]:
    every = (start + timedelta(days=i) for i in range((end - start).days + 1))
    return [day for day in every if is_trading_day(day)]
