"""Form 4 filings as the SEC lists and keeps them (M13l). No person's name is in any of this."""

from __future__ import annotations

from datetime import datetime
from decimal import Decimal
from typing import Literal

from pydantic import BaseModel, Field


class SecAnswer(BaseModel):
    """``could_not_ask`` says nothing about any filing. ``unreadable`` is an answer that came and
    was not what it should be, so asking again would not help."""

    outcome: Literal["found", "could_not_ask", "unreadable"]
    detail: str | None = None
    # Set when the SEC asked for fewer requests: nothing is sent to it for this long.
    quiet_seconds: int | None = None


class ListedFiling(BaseModel):
    accession_number: str
    # "4", or "4/A" for one that amends another.
    form: str
    # The number its documents are kept under. Any filer on it will do.
    cik: int
    # Null when the list has no row for the company itself.
    issuer_cik: int | None = None
    # The list's own time for it, which is taken to be when the SEC accepted it.
    accepted_at: datetime | None = None


class ListedFilings(SecAnswer):
    """The newest, in the list's order, one for each filing."""

    filings: list[ListedFiling] = Field(default_factory=list)
    # The list was as long as it can be, so there may have been more.
    full: bool = False
    # Rows left out because they could not be read.
    unreadable: int = 0
    # What the SEC's own clock said when it answered, to the second.
    answered_at: datetime | None = None


class Owner(BaseModel):
    """What one person who filed it is to the company."""

    officer: bool
    director: bool
    ten_percent: bool


class Trade(BaseModel):
    """One row of the table of shares. Options and the like are in another table, which is not read.

    Null is what the row does not say: a price can be in a footnote alone.
    """

    code: str | None = None
    acquired: bool | None = None
    shares: Decimal | None = None
    price: Decimal | None = None


class InsiderFiling(SecAnswer):
    accession_number: str
    form: str | None = None
    accepted_at: datetime | None = None
    issuer_cik: int | None = None
    issuer_name: str | None = None
    # As the filer typed it: it can be NONE, or have an exchange in front.
    symbol: str | None = None
    owners: list[Owner] = Field(default_factory=list)
    trades: list[Trade] = Field(default_factory=list)
