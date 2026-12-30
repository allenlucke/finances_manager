"""What the paper broker says about option contracts and about its own account (M13f).

None of this is the ledger. The shares and the cash here are the paper account's.
"""

from __future__ import annotations

from datetime import date, datetime
from decimal import Decimal
from typing import Literal

from pydantic import BaseModel, Field

OptionKind = Literal["call", "put"]


class OptionContract(BaseModel):
    symbol: str = Field(description="The contract's name, which is what an order is sent with")
    underlying: str
    kind: OptionKind
    expires_on: date
    strike: Decimal
    status: str
    tradable: bool
    # What one contract delivers. Not 100 after a merger or an odd split of the share.
    shares: int
    close_price: Decimal | None = None
    close_date: date | None = None
    open_interest: int | None = None


class OptionContractAnswer(BaseModel):
    """``contract`` is null when the broker answered that it has no such contract."""

    contract: OptionContract | None = None


class OptionContracts(BaseModel):
    contracts: list[OptionContract]
    # False when there were more than are read.
    whole: bool = True


class OptionExpirations(BaseModel):
    expirations: list[date]
    whole: bool = True


class PaperPosition(BaseModel):
    symbol: str
    asset_class: str
    # Below zero when it was sold and not owned.
    quantity: Decimal
    quantity_available: Decimal | None = None
    average_entry_price: Decimal | None = None
    # The four below only for an option.
    root: str | None = None
    kind: OptionKind | None = None
    expires_on: date | None = None
    strike: Decimal | None = None


class PaperAccount(BaseModel):
    broker: str
    # Null when the broker did not say, which is not zero.
    options_level: int | None = None
    options_buying_power: Decimal | None = None
    cash: Decimal | None = None
    positions: list[PaperPosition]


class OptionQuote(BaseModel):
    """One contract's bid and ask, always an estimate. Null on a side nobody quoted."""

    symbol: str
    outcome: Literal["found", "no_quote", "could_not_ask"]
    bid: Decimal | None = None
    ask: Decimal | None = None
    as_of: datetime | None = None
    detail: str | None = None
