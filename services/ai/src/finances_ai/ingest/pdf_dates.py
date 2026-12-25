"""Dates as a printed statement writes them.

A statement's rows usually say ``12/14`` and leave the year to the period at the top of the page.
Two things are therefore decided once for the file and never row by row: whether the month comes
first, and which year a day without one falls in. The period settles both. Nothing here falls back
on today's date: a statement from 2019 read this year would land in this year, and look right.
"""

from __future__ import annotations

import re
from collections.abc import Iterable
from dataclasses import dataclass
from datetime import date, timedelta

_MONTHS = ("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
_MONTH = (
    r"jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|apr(?:il)?|may|june?|july?|aug(?:ust)?|"
    r"sept?(?:ember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?"
)

DATE = re.compile(
    r"(?<![\w/])(?:"
    r"(?P<iy>\d{4})-(?P<im>\d{2})-(?P<id>\d{2})"
    r"|(?P<a>\d{1,2})(?P<sep>[/-])(?P<b>\d{1,2})(?:(?P=sep)(?P<y>\d{4}|\d{2}))?"
    rf"|(?P<mon>{_MONTH})\.?\s?(?P<md>\d{{1,2}})(?:st|nd|rd|th)?(?:,\s?(?P<my>\d{{4}})|\s(?P<my2>20\d{{2}}))?"
    rf"|(?P<dd>\d{{1,2}})[\s-](?P<dmon>{_MONTH})\.?(?:-(?P<dy>\d{{4}}|\d{{2}})|\s(?P<dy2>20\d{{2}}))?"
    r")(?![\w/])",
    re.IGNORECASE,
)

_THROUGH = re.compile(r"^\s*(?:through|thru|to|until|[-–—])\s*$", re.IGNORECASE)
# "March 1 - 31, 2026": the second half names no month of its own.
_SAME_MONTH = re.compile(
    rf"\b(?P<mon>{_MONTH})\.?\s(?P<first>\d{{1,2}})\s?[-–—]\s?(?P<last>\d{{1,2}}),?\s(?P<year>20\d{{2}})\b",
    re.IGNORECASE,
)
_PERIOD_WORDS = re.compile(r"\b(?:period|cycle|statement)\b", re.IGNORECASE)
_END_LABEL = re.compile(
    r"\b(?:statement\s+(?:closing\s+|ending\s+)?date|closing\s+date|(?:period|statement)\s+ending|"
    r"(?:ending|closing|new)\s+balance\s+(?:on|as\s+of))\b[\s:]*$",
    re.IGNORECASE,
)
_START_LABEL = re.compile(
    r"\b(?:beginning|opening|previous)\s+balance\s+(?:on|as\s+of)\b[\s:]*$", re.IGNORECASE
)

# A cycle runs about a month and a quarterly statement three. Anything longer is some other range:
# a promotional rate, or the year's interest.
_LONGEST_PERIOD = timedelta(days=100)
# How far outside the period a row may still be dated. A card lists a purchase by the day it was
# made, which can be well before the cycle it posted in.
_BEFORE = timedelta(days=100)
_AFTER = timedelta(days=10)


@dataclass(frozen=True)
class DateText:
    """A date as printed. ``a`` and ``b`` are month and day, in whichever order the file uses."""

    a: int
    b: int
    year: int | None
    # A month written as a word, or a year written first, leaves no question of order.
    ordered: bool

    def month_day(self, month_first: bool) -> tuple[int, int]:
        return (self.a, self.b) if self.ordered or month_first else (self.b, self.a)

    def on(self, year: int, month_first: bool) -> date | None:
        month, day = self.month_day(month_first)
        try:
            return date(year, month, day)
        except ValueError:
            return None


@dataclass(frozen=True)
class Period:
    start: date | None
    end: date

    @property
    def first(self) -> date:
        """The first day, or a month before the last when only the last is stated."""
        return self.start or self.end - timedelta(days=31)


@dataclass(frozen=True)
class Calendar:
    """How every date in one file is read."""

    month_first: bool
    period: Period | None

    def read(self, text: DateText) -> date | None:
        if text.year is not None:
            return text.on(text.year, self.month_first)
        if self.period is None:
            return None
        # The year that puts the day nearest the period: a December row on a statement that ends
        # in January is last year's.
        years = range(self.period.first.year - 1, self.period.end.year + 2)
        candidates = [day for year in years if (day := text.on(year, self.month_first))]
        return min(candidates, key=self._distance, default=None)

    def _distance(self, day: date) -> int:
        assert self.period is not None
        if day < self.period.first:
            return (self.period.first - day).days
        # A row dated after the statement ends is the less likely reading of the two.
        return 3 * max(0, (day - self.period.end).days)

    def fits(self, day: date) -> bool:
        if self.period is None:
            return True
        return self.period.first - _BEFORE <= day <= self.period.end + _AFTER


def date_text(match: re.Match[str]) -> DateText:
    part = match.groupdict()
    if part["iy"]:
        return DateText(int(part["im"]), int(part["id"]), int(part["iy"]), True)
    if part["a"]:
        return DateText(int(part["a"]), int(part["b"]), _year(part["y"]), False)
    if part["mon"]:
        return DateText(
            _month(part["mon"]), int(part["md"]), _year(part["my"] or part["my2"]), True
        )
    return DateText(_month(part["dmon"]), int(part["dd"]), _year(part["dy"] or part["dy2"]), True)


def is_range(text: str) -> bool:
    """Whether the text opens with one date running to another, as a statement's period does."""
    found = list(DATE.finditer(text))
    return len(found) > 1 and bool(_THROUGH.match(text[found[0].end() : found[1].start()]))


def resolve_calendar(texts: list[str], rows: Iterable[DateText]) -> tuple[Calendar, str | None]:
    """Decide the order of day and month, and the period, from the whole file at once.

    Both orders are tried. One that cannot read every row, or that puts rows far outside the
    statement's own period, loses. When both survive and disagree, the month comes first, as it
    does at every bank registered here, and the file says that was a guess.
    """
    dated = list(rows)
    best: list[tuple[int, Calendar, list[date | None]]] = []
    for month_first in (True, False):
        calendar = Calendar(month_first, find_period(texts, month_first))
        days = [calendar.read(text) for text in dated]
        score = 0
        if all(day is not None for day in days):
            score = 1
            if calendar.period and all(calendar.fits(day) for day in days if day):
                inside = all(
                    calendar.period.first <= day <= calendar.period.end for day in days if day
                )
                score = 3 if inside else 2
        best.append((score, calendar, days))

    (us, us_calendar, us_days), (other, other_calendar, other_days) = best
    if other > us:
        return other_calendar, None
    note = None
    if us == other and us > 0 and us_days != other_days:
        note = (
            "The dates in this file could be read as either month/day or day/month; read as "
            "month/day. Check one against the bank's site."
        )
    return us_calendar, note


def find_period(texts: list[str], month_first: bool) -> Period | None:
    """The period the statement says it covers, or the day it says it was drawn up."""
    ranges: list[tuple[bool, Period]] = []
    ends: list[date] = []
    starts: list[date] = []
    previous = ""
    for text in texts:
        named = bool(_PERIOD_WORDS.search(text) or _PERIOD_WORDS.search(previous))
        previous = text
        for match in _SAME_MONTH.finditer(text):
            year, month = int(match["year"]), _month(match["mon"])
            start = DateText(month, int(match["first"]), year, True).on(year, True)
            end = DateText(month, int(match["last"]), year, True).on(year, True)
            if start and end and start <= end:
                ranges.append((named, Period(start, end)))
        found = list(DATE.finditer(text))
        for first, second in zip(found, found[1:], strict=False):
            if _THROUGH.match(text[first.end() : second.start()]):
                period = _between(date_text(first), date_text(second), month_first)
                if period:
                    ranges.append((named, period))
        for match in found:
            printed = date_text(match)
            day = printed.on(printed.year, month_first) if printed.year else None
            if day and _END_LABEL.search(text[: match.start()]):
                ends.append(day)
            elif day and _START_LABEL.search(text[: match.start()]):
                starts.append(day)

    for wanted in (True, False):
        for named, period in ranges:
            if named == wanted:
                return period
    if ends:
        start = starts[0] if starts and starts[0] <= ends[0] else None
        return Period(start, ends[0])
    return None


def _between(first: DateText, second: DateText, month_first: bool) -> Period | None:
    if second.year is None:
        return None
    end = second.on(second.year, month_first)
    start = first.on(first.year or second.year, month_first)
    if start and end and first.year is None and start > end:
        start = first.on(second.year - 1, month_first)
    if start is None or end is None or not timedelta(0) <= end - start <= _LONGEST_PERIOD:
        return None
    return Period(start, end)


def _month(name: str) -> int:
    return _MONTHS.index(name[:3].lower()) + 1


def _year(digits: str | None) -> int | None:
    if not digits:
        return None
    return int(digits) if len(digits) == 4 else 2000 + int(digits)
