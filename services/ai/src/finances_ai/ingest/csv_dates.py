"""How a CSV's dates are read: one format for the whole file, never one per row."""

from __future__ import annotations

from datetime import date, datetime

_DATE_FORMAT_NAMES = {
    "%m/%d/%Y": "month/day/year",
    "%d/%m/%Y": "day/month/year",
    "%Y-%m-%d": "year-month-day",
}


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
            "Dates in this file do not all fit one format; each row was read with the first format "
            "that fits it. Check the dates before trusting the import."
        )

    chosen = candidates[0]
    if len(candidates) > 1:
        differing = [
            value for value in readable if len({_try_one(value, fmt) for fmt in candidates}) > 1
        ]
        if differing:
            return (chosen,), (
                f"{len(differing)} dates such as {differing[0].strip()!r} could be read as either "
                f"month/day or day/month; read as {_DATE_FORMAT_NAMES.get(chosen, chosen)}. "
                "Check one against the bank's site."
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
        raise ValueError(f"Unrecognized date {value!r} (tried {', '.join(formats)})")
    return parsed
