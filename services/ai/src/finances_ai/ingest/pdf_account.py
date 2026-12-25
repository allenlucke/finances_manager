"""Which account a PDF statement says it is for: the last four digits, and nothing more of it.

Used only to refuse a statement sent to the wrong account, so a wrong answer here blocks a right
import. It answers only when the page is plain about it: a labelled number, above the first
transaction, in a phrase that is not about some other account ("overdraft protection from savings
ending in 5678"), and only one of them. The full number is read, cut to four digits, and dropped
(docs/SECURITY.md).
"""

from __future__ import annotations

import re
from collections.abc import Iterator

from finances_ai.ingest.common import last_four
from finances_ai.ingest.pdf_text import Line

_ACCOUNT_NUMBER = re.compile(
    r"\b(?:account|acct\.?)\s*(?:number|num\b\.?|no\b\.?|#)", re.IGNORECASE
)
# Weaker: a card has a number for each person who carries one, and a sentence can name any account.
_OTHER = re.compile(
    r"\b(?:card\s*(?:number|no\b\.?|#)|(?:account|acct\.?|card|checking|savings)\s*:"
    r"|(?:account|acct\.?|card|checking|savings)\s+(?=(?:ending|ends)\b))",
    re.IGNORECASE,
)
# What may stand between the label and the number.
_BETWEEN = re.compile(
    r"\s*\(?\s*(?:(?:ending|ends)(?:\s+(?:in|with))?)?\s*\)?\s*[:.]?\s*", re.IGNORECASE
)
# Digits, or the marks that hide them, in groups with one space or hyphen between.
_NUMBER = re.compile(r"(?<![\w/.,$-])[\dXx*•.]+(?:[ -][\dXx*•]+)*(?![\w/,]|\.\d)")
_PHONE = re.compile(r"^(?:1[ -])?\d{3}[ -]\d{3}[ -]\d{4}$")
_YEAR = re.compile(r"^(?:19|20)\d\d$")
_ANOTHER_ACCOUNT = re.compile(
    r"\b(?:auto\w*|overdraft|linked|transfer\w*|from|to|into|routing|paid|pays?|direct)\b",
    re.IGNORECASE,
)
_NEXT_COLUMN = re.compile(r"\s{3,}")
# An account number is at least this long, so a longer first group is the whole of one and what
# follows it is another column set close.
_WHOLE = 7
# How far a figure may sit from the heading above it, in characters.
_LEAN = 3


def account_last_four(lines: list[Line]) -> tuple[str | None, bool]:
    """The last four, or None; and whether that is because the pages name more than one account."""
    for label in (_ACCOUNT_NUMBER, _OTHER):
        found = set(_numbers(lines, label))
        if found:
            return (found.pop(), False) if len(found) == 1 else (None, True)
    return None, False


def _numbers(lines: list[Line], label: re.Pattern[str]) -> Iterator[str]:
    for index, line in enumerate(lines):
        for match in label.finditer(line.text):
            starts = [gap.end() for gap in _NEXT_COLUMN.finditer(line.text, 0, match.start())]
            ends = _NEXT_COLUMN.search(line.text, match.end())
            phrase = line.text[
                starts[-1] if starts else 0 : ends.start() if ends else len(line.text)
            ]
            if _ANOTHER_ACCOUNT.search(phrase):
                continue
            between = _BETWEEN.match(line.text, match.end())
            at = between.end() if between else match.end()
            beside = _NUMBER.match(line.text, at)
            four = _four(beside.group()) if beside else None
            heading = label is _ACCOUNT_NUMBER and at >= (ends.start() if ends else len(line.text))
            if not four and heading and index + 1 < len(lines):
                four = _underneath(lines[index + 1], line.page, match)
            if four:
                yield four


def _underneath(below: Line, page: int, label: re.Match[str]) -> str | None:
    """The number printed under a heading that has nothing beside it."""
    if below.page != page:
        return None
    for number in _NUMBER.finditer(below.text):
        beneath = number.start() <= label.end() + _LEAN and number.end() >= label.start() - _LEAN
        if beneath and (four := _four(number.group())):
            return four
    return None


def _four(printed: str) -> str | None:
    """None when the last group is shorter than four digits: a suffix, and nobody can say which four
    the person knows the account by."""
    if _PHONE.match(printed) or _YEAR.match(printed):
        return None
    groups = re.split(r"[ -]", printed)
    whole = len(groups[0]) >= _WHOLE and " " in printed
    return last_four(groups[0] if whole else groups[-1])
