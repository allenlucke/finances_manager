"""What a day study adds to a backtest result (D-19). See ``market/studies.py``."""

from __future__ import annotations

from datetime import date
from decimal import Decimal

from pydantic import BaseModel, Field


class StudyUniverse(BaseModel):
    """The fixed list of symbols, and how it came to be."""

    name: str
    chosen_on: date
    how: str
    caution: str
    symbols: list[str]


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


class DayCount(BaseModel):
    label: str
    days: int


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
    # Requests made to the price source for this symbol.
    requests: int
