"""What a day study adds to a backtest result (D-19). See ``market/studies.py``."""

from __future__ import annotations

from datetime import date
from decimal import Decimal

from pydantic import BaseModel, Field


class StudyUniverse(BaseModel):
    """A fixed list of symbols, and how it came to be."""

    # What it is asked for by, and what a kept result names it by.
    key: str
    name: str
    chosen_on: date
    how: str
    caution: str
    symbols: list[str]
    # Chosen by a rule that reads nothing after the study begins, and not from what trades today.
    by_rule: bool = False
    # What to call its members where that says which list it is. None: only their number is said.
    holds: str | None = None


class StudySlice(BaseModel):
    """One rule over one stretch of days, starting fresh with the starting cash.

    Averages are per trade and to a thousandth of a percent, because an edge this size is
    invisible at two decimals. ``avg_cost_pct`` is what slippage and commission took: gross less
    net.
    """

    label: str
    days: int
    trades: int
    avg_gross_pct: Decimal | None = None
    avg_cost_pct: Decimal | None = None
    avg_net_pct: Decimal | None = None
    win_rate_pct: Decimal | None = None
    total_return_pct: Decimal
    benchmark_return_pct: Decimal
    # The same trade every day with no signal, same costs. Only the overnight study has one.
    every_day_trades: int | None = None
    every_day_avg_gross_pct: Decimal | None = None
    every_day_avg_net_pct: Decimal | None = None
    every_day_return_pct: Decimal | None = None
    # The same trades with no slippage and no commission.
    total_gross_return_pct: Decimal | None = None
    # The share of days it held any shares. Buy and hold is always 100.
    exposure_pct: Decimal | None = None
    # The largest fall from a high to a later low, at daily closes, for each side.
    max_drawdown_pct: Decimal | None = None
    benchmark_max_drawdown_pct: Decimal | None = None
    # Only for a portfolio rule whose benchmark is not SPY itself.
    spy_return_pct: Decimal | None = None
    spy_max_drawdown_pct: Decimal | None = None


class DayCount(BaseModel):
    label: str
    days: int


class MonthPicks(BaseModel):
    # The day the holdings were bought, at its open.
    bought_on: date
    symbols: list[str]
    # Each one's share of the money, in percent. None: equal parts.
    parts: list[Decimal] | None = None


class PortfolioReport(BaseModel):
    """What a rule that holds many at once held, and what its slices are compared with."""

    size: int
    top: int
    # What the list is made of, as "funds". None for the default list.
    holds: str | None = None
    # For a rule with its own few funds: what it holds, as "SPY and BIL". None for one that ranks a
    # list, which is said as the top so many of it.
    held: str | None = None
    # What it is compared with, as "SPY alone". None: all of its list, held equally.
    against: str | None = None
    # What was held each month, best ranked first.
    picks: list[MonthPicks]


class StudyReport(BaseModel):
    # The rule in a sentence, with the readings that were chosen.
    rule: str
    slippage_bps: Decimal
    commission_per_order: Decimal
    whole: StudySlice
    in_sample: StudySlice | None = None
    out_of_sample: StudySlice | None = None
    # By the calendar year a trade was entered in.
    years: list[StudySlice]
    # The strategy's other readings over the same days. Empty when it has only one.
    readings: list[StudySlice] = Field(default_factory=list)
    # What every day in the period was: a trade, or the reason there was none.
    days: list[DayCount]
    # How half days, gaps, splits and dividends were handled.
    handling: list[str]
    # What to doubt about the rule itself, whatever the symbol. Also in the result's warnings.
    cautions: list[str] = Field(default_factory=list)
    # The key of the named list it ran on. None for the default list or a symbol asked by name.
    universe: str | None = None
    portfolio: PortfolioReport | None = None
    # Requests made to the price source for this symbol.
    requests: int
