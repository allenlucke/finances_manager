"""How a CSV's dates are read: one format for the whole file, never one per row."""

from __future__ import annotations

from datetime import date, datetime

from finances_ai.ingest.common import quoted

# How a person would say each format, and one date that can only be read that way. The codes
# themselves are never shown: these sentences go to the person as they are.
_IN_WORDS = {
    "%m/%d/%Y": "month/day/year, like 03/25/2026",
    "%d/%m/%Y": "day/month/year, like 25/03/2026",
    "%Y-%m-%d": "year-month-day, like 2026-03-25",
    "%m/%d/%y": "month/day/year with two digits for the year, like 03/25/26",
}


def in_words(formats: tuple[str, ...]) -> str:
    """The date styles as a person would name them, each with an example."""
    return "; or ".join(_IN_WORDS[fmt] for fmt in formats)


def resolve_date_formats(
    values: list[str], formats: tuple[str, ...]
) -> tuple[tuple[str, ...], str | None]:
    """Pick the one date format that fits the whole file, and say when that choice was a guess.

    ``03/04/2026`` is March 4th in one country and April 3rd in another, and a format list that
    offers both (``generic`` does) used to pick per row, first fit wins, with no warning. Now the
    candidates are the formats that parse *every* date in the file. One candidate: use it, and only
    it, so a stray row cannot be read differently from its neighbours. Several that agree on every
    value: no ambiguity, use the first. Several that disagree: the first still wins, because a
    month-first default is right for every bank registered here, but the file is flagged so the
    person can check one date against the bank's site. None: the file mixes formats or is broken;
    fall back to per-row first-fit and say so.

    Only values that at least one format can read take part, so footer prose does not vote.
    """
    if len(formats) < 2:
        return formats, None

    readable = [value for value in values if try_date(value, formats) is not None]
    if not readable:
        return formats, None

    candidates = [
        fmt for fmt in formats if all(_try_one(value, fmt) is not None for value in readable)
    ]
    if not candidates:
        return formats, (
            "The dates in this file are not all written the same way, so each row was read in the "
            f"first of these that fits it: {in_words(formats)}. "
            "Check the dates before trusting the import."
        )

    chosen = candidates[0]
    if len(candidates) > 1:
        differing = [
            value for value in readable if len({_try_one(value, fmt) for fmt in candidates}) > 1
        ]
        if differing:
            example = differing[0].strip()
            read = _try_one(example, chosen)
            assert read is not None  # every candidate reads every one of these
            some = (
                f"The date {quoted(example)}"
                if len(differing) == 1
                else f"{len(differing)} dates such as {quoted(example)}"
            )
            return (chosen,), (
                f"{some} could be read as either month/day or day/month. This file was read as "
                f"{_IN_WORDS[chosen].partition(',')[0]}, so {quoted(example)} is "
                f"{read:%B} {read.day}, {read.year}. Check one against the bank's site."
            )
    return (chosen,), None


def _try_one(value: str, fmt: str) -> date | None:
    try:
        return datetime.strptime(value.strip(), fmt).date()
    except ValueError:
        return None


def try_date(value: str, formats: tuple[str, ...]) -> date | None:
    for fmt in formats:
        parsed = _try_one(value, fmt)
        if parsed is not None:
            return parsed
    return None


def parse_date(value: str, formats: tuple[str, ...]) -> date:
    parsed = try_date(value, formats)
    if parsed is None:
        wrong = f"{quoted(value)} cannot be read as a date" if value.strip() else "it has no date"
        raise ValueError(f"{wrong}. Dates here are {in_words(formats)}")
    return parsed
