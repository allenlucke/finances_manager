"""What a source says about one symbol besides its price (M7, D-18): what it is, what it paid out,
and what was written about it.

``outcome`` says what kind of answer each one is, and the kinds are not one another:

  found             there is something here
  nothing_in_range  the source was asked, and has nothing in those dates
  not_carried       every source asked says it does not have the symbol
  not_in_plan       the source refused because the account's plan does not cover it
  could_not_ask     no answer, or none that could be read. Says nothing about the symbol.
"""

from __future__ import annotations

from datetime import date, datetime
from decimal import Decimal
from typing import Literal

from pydantic import BaseModel, Field


class SymbolAnswer(BaseModel):
    symbol: str
    outcome: Literal["found", "nothing_in_range", "not_carried", "not_in_plan", "could_not_ask"]
    source: str | None = Field(default=None, description="alpaca, tiingo, sec or fake")
    # Whether this answer cost one of the second source's requests.
    second_asked: bool = False
    detail: str | None = Field(default=None, description="Why it could not be asked, in a sentence")


class SymbolAbout(SymbolAnswer):
    """Null means the source did not say, never no."""

    name: str | None = None
    exchange: str | None = None
    asset_class: str | None = None
    status: str | None = None
    tradable: bool | None = None
    fractionable: bool | None = None
    description: str | None = None
    # The first and last day the source has a price for.
    priced_from: date | None = None
    priced_to: date | None = None


class Dividend(BaseModel):
    ex_date: date
    # Dollars for each share, as it was that day: not adjusted for a later split.
    amount: Decimal = Field(gt=0, allow_inf_nan=False)
    payable_date: date | None = None
    special: bool = False


class ShareSplit(BaseModel):
    """``new_shares`` for every ``old_shares`` held: 10 for 1, or 1 for 20."""

    ex_date: date
    old_shares: Decimal = Field(gt=0, allow_inf_nan=False)
    new_shares: Decimal = Field(gt=0, allow_inf_nan=False)


class SymbolActions(SymbolAnswer):
    """Newest first."""

    since: date
    dividends: list[Dividend] = Field(default_factory=list)
    splits: list[ShareSplit] = Field(default_factory=list)


class Headline(BaseModel):
    headline: str
    source: str | None = None
    at: datetime
    # http or https, or nothing.
    url: str | None = None


class SymbolNews(SymbolAnswer):
    """Newest first."""

    since: date
    articles: list[Headline] = Field(default_factory=list)


FilingKind = Literal[
    "results",
    "event",
    "quarterly_report",
    "annual_report",
    "insider",
    "large_holder",
    "other",
]


class Filing(BaseModel):
    accession_number: str
    form: str
    filed_on: date
    accepted_at: datetime | None = None
    # The numbers of an 8-K's items. Empty for every other form.
    items: list[str] = Field(default_factory=list)
    kind: FilingKind
    # What it is, in plain words. Empty when only its form's name is known.
    words: list[str] = Field(default_factory=list)
    primary_document: str | None = None
    url: str | None = None


class SymbolFilings(SymbolAnswer):
    """Newest first. ``since`` is the first day asked about, which is where "none" begins."""

    since: date
    cik: int | None = None
    filings: list[Filing] = Field(default_factory=list)


class OptionExpiration(BaseModel):
    """What a call and a put at the strike nearest the share's price cost together, by the midpoint
    of estimated quotes, and that as a percent of the share's price."""

    expires_on: date
    strike: Decimal
    straddle: Decimal
    move_pct: Decimal


class SkippedExpiration(BaseModel):
    expires_on: date
    why: str


class LargeContract(BaseModel):
    """One contract whose volume was at least 500 and five times what was open."""

    kind: Literal["call", "put"]
    strike: Decimal
    expires_on: date
    volume: int
    open_interest: int


class SymbolOptions(BaseModel):
    """One share's options after one session (M13e): those that expire after ``day`` and by
    ``until``. Estimates, from a feed whose trades are 15 minutes late."""

    symbol: str
    # nothing_listed: the source answered, and the share has no options in those dates.
    outcome: Literal["found", "nothing_listed", "could_not_ask"]
    source: str
    detail: str | None = Field(default=None, description="Why it could not be asked")
    day: date
    until: date
    # The share's close that day, as the caller gave it.
    price: Decimal
    contracts: int = 0
    # False when there were more pages than are read, so the totals are of a part.
    whole: bool = True
    # Nearest first.
    expirations: list[OptionExpiration] = Field(default_factory=list)
    skipped: list[SkippedExpiration] = Field(default_factory=list)
    call_volume: int = 0
    put_volume: int = 0
    # Puts for each call. Null when no call traded.
    put_call_ratio: Decimal | None = None
    # Null when the source gave none. The newest day any of it is as of.
    call_open_interest: int | None = None
    put_open_interest: int | None = None
    open_interest_date: date | None = None
    # Largest first, at most five.
    large: list[LargeContract] = Field(default_factory=list)
    # The source's own, 0.31 for 31%. Null when it gave none.
    implied_volatility: Decimal | None = None
    implied_volatility_expires_on: date | None = None
    notes: list[str] = Field(default_factory=list)
