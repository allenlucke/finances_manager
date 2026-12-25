"""Round trips into money, and what to doubt about them, for every study that trades one symbol.

A rule becomes a list of ``Trip``. ``score`` turns trips into money over any stretch of days, for
the rule, its baseline and its other readings, with buy and hold over the same days beside it, so
no comparison is made with two pencils. ``studies.py`` has the rules that need the inside of a
day, ``daily_studies.py`` the ones that read a bar a day. ``rotation.py`` holds many symbols at
once and shares only the doubts.
"""

from __future__ import annotations

from collections import Counter
from collections.abc import Sequence
from dataclasses import dataclass, field
from datetime import date, datetime
from decimal import ROUND_HALF_UP, Decimal
from itertools import groupby
from typing import Protocol

from finances_ai.market.backtest import (
    PCT,
    _count,
    _fill_price,
    _metrics,
    _Run,
    largest_drop,
    pct,
)
from finances_ai.models import BacktestMetrics, BacktestRequest, BacktestTrade
from finances_ai.study_models import StudySlice

THOUSANDTH = Decimal("0.001")
# Fifty symbols are kept at a time, so each keeps fewer trades than a single backtest does.
MAX_TRADES = 100
FEWEST_DAYS = 3
# Fewer days than this is not a period worth scoring by itself.
FEWEST_HELD_OUT = 20
BIG_MOVE = Decimal("0.15")
ROUGH_PRICE = Decimal("0.0005")
# Held on fewer days than this, a rule is not carrying what buy and hold carries.
ALWAYS_IN = Decimal(95)
FAKE = (
    "These bars are fake: a deterministic random walk from the fake provider. The result says "
    "nothing about any market."
)
NO_HELD_OUT = "Too few days to hold back an out-of-sample part; none was."


class Day(Protocol):
    """What scoring needs of a day, whether it was read whole or reduced from its inside."""

    day: date
    ts: datetime  # the session's close
    first_ts: datetime
    first_open: Decimal
    last: Decimal
    bars: int


@dataclass(frozen=True)
class Trip:
    """A buy and the sale that ends it, at the printed prices, before any cost."""

    entry_day: int
    exit_day: int
    entry: Decimal
    exit: Decimal
    entered_at: datetime
    exited_at: datetime
    reason_in: str
    reason_out: str
    # Not sold: valued at the last price, as buy and hold is. Nothing is paid to leave.
    marked: bool = False
    # Days it held shares, where the entry and exit days do not say it.
    days: int | None = None

    @property
    def gross(self) -> Decimal:
        return self.exit / self.entry - 1

    @property
    def days_held(self) -> int:
        return max(1, self.exit_day - self.entry_day) if self.days is None else self.days

    @property
    def same_day(self) -> bool:
        return self.entry_day == self.exit_day and not self.marked


@dataclass
class Plan:
    """What a rule would have done, and what every day was."""

    trips: list[Trip] = field(default_factory=list)
    days: Counter = field(default_factory=Counter)


@dataclass(frozen=True)
class Stretch:
    """A label and the days it covers, first and last, both included."""

    label: str
    lo: int
    hi: int

    @property
    def count(self) -> int:
        return self.hi - self.lo + 1


def split(first: int, last: int, held_out: Decimal) -> list[Stretch]:
    """In sample and out of sample, or nothing when either would be too short to score."""
    count = last - first + 1
    cut = int(count * (1 - held_out))
    if min(cut, count - cut) < FEWEST_HELD_OUT:
        return []
    return [
        Stretch("In sample", first, first + cut - 1),
        Stretch("Out of sample", first + cut, last),
    ]


def by_year(days: Sequence[Day], first: int = 0) -> list[Stretch]:
    return [
        Stretch(str(year), group[0], group[-1])
        for year, found in groupby(range(first, len(days)), key=lambda i: days[i].day.year)
        if (group := list(found))
    ]


def said_date(at: datetime | date) -> str:
    return f"{at:%b} {at.day}, {at.year}"


def mean(values: Sequence[Decimal]) -> Decimal | None:
    return sum(values, Decimal(0)) / len(values) if values else None


def percent(ratio: Decimal | None) -> Decimal | None:
    return None if ratio is None else (ratio * 100).quantize(THOUSANDTH, ROUND_HALF_UP)


def costless(request: BacktestRequest) -> BacktestRequest:
    return request.model_copy(
        update={"slippage_bps": Decimal(0), "commission_per_order": Decimal(0)}
    )


# --- money ---------------------------------------------------------------------------------------


@dataclass
class Sim:
    run: _Run
    skipped: int


def simulate(
    days: Sequence[Day],
    where: Stretch,
    trips: list[Trip],
    benchmark: Decimal,
    request: BacktestRequest,
) -> Sim:
    """All the cash into each trip in turn, whole shares, marked at each session's last trade.

    ``trips`` are the stretch's own. One entered on its last day may end after it; its result
    belongs to the stretch it was entered in. The curve opens with the starting cash, so a loss on
    the first day counts as a drawdown.
    """
    lo, hi = where.lo, where.hi
    cash = request.initial_cash
    commission = request.commission_per_order
    equity = [cash]
    trades: list[BacktestTrade] = []
    cursor = lo
    held_days = skipped = 0

    def mark_before(day: int, quantity: int) -> None:
        nonlocal cursor
        while cursor < day and cursor <= hi:
            equity.append(cash + quantity * days[cursor].last)
            cursor += 1

    for trip in trips:
        mark_before(trip.entry_day, 0)
        bought = _fill_price(trip.entry, "buy", request.slippage_bps)
        sold, leaving = _out(trip, request)
        quantity = int((cash - commission) / bought)
        if quantity <= 0:
            skipped += 1
            continue
        basis = quantity * bought + commission
        cash -= basis
        mark_before(trip.exit_day, quantity)
        proceeds = quantity * sold - leaving
        cash += proceeds
        held_days += trip.days_held
        trades.append(
            BacktestTrade(
                entered_at=trip.entered_at,
                exited_at=trip.exited_at,
                quantity=quantity,
                entry_price=bought,
                exit_price=sold,
                pnl=(proceeds - basis).quantize(PCT, ROUND_HALF_UP),
                return_pct=pct((proceeds - basis) / basis),
                reason_in=trip.reason_in,
                reason_out=trip.reason_out,
                same_day=trip.same_day,
            )
        )
    mark_before(hi + 1, 0)
    if trips and trips[-1].exit_day > hi:
        equity[-1] = cash
    open_at_end = bool(trips) and trips[-1].marked
    return Sim(_Run(equity, trades, held_days, benchmark, open_at_end), skipped)


def _out(trip: Trip, request: BacktestRequest) -> tuple[Decimal, Decimal]:
    """The price a trip leaves at, and the commission for leaving."""
    if trip.marked:
        return trip.exit, Decimal(0)
    return _fill_price(trip.exit, "sell", request.slippage_bps), request.commission_per_order


def hold_curve(
    days: Sequence[Day],
    where: Stretch,
    bought: tuple[int, Decimal] | None,
    request: BacktestRequest,
) -> list[Decimal]:
    """The backtester's benchmark day by day: one buy with the same costs, marked at each last
    trade. ``bought`` is the first day it is held at the close, and the price printed at the buy.
    None when there was nothing to buy."""
    cash = request.initial_cash
    if bought is None:
        return [cash] * (where.count + 1)
    first, printed = bought
    price = _fill_price(printed, "buy", request.slippage_bps)
    held = max(0, int((cash - request.commission_per_order) / price))
    left = cash - held * price - request.commission_per_order if held else cash
    waiting = [cash] * (first - where.lo + 1)
    return waiting + [left + held * days[i].last for i in range(first, where.hi + 1)]


def _net(trip: Trip, request: BacktestRequest) -> Decimal:
    """What a trip returned after costs, sized at the starting cash.

    Not read off the simulated trades: those shrink or grow with the account, and an average over
    them would weigh a year by how the years before it went.
    """
    bought = _fill_price(trip.entry, "buy", request.slippage_bps)
    sold, leaving = _out(trip, request)
    shares = max(1, int((request.initial_cash - request.commission_per_order) / bought))
    basis = shares * bought + request.commission_per_order
    return (shares * sold - leaving) / basis - 1


def average_net(trips: list[Trip], request: BacktestRequest) -> Decimal | None:
    return mean([_net(t, request) for t in trips])


@dataclass(frozen=True)
class Scored:
    sim: Sim
    slice: StudySlice


def score(
    days: Sequence[Day],
    where: Stretch,
    trips: list[Trip],
    bought: tuple[int, Decimal] | None,
    request: BacktestRequest,
) -> Scored:
    """One rule over one stretch, starting fresh with the starting cash, and holding beside it."""
    start = request.initial_cash
    hold = hold_curve(days, where, bought, request)
    benchmark = hold[-1] / start - 1
    sim = simulate(days, where, trips, benchmark, request)
    free = simulate(days, where, trips, benchmark, costless(request))
    gross = mean([t.gross for t in trips])
    nets = [_net(t, request) for t in trips]
    net = mean(nets)
    equity = sim.run.equity
    return Scored(
        sim,
        StudySlice(
            label=where.label,
            days=where.count,
            trades=len(trips),
            avg_gross_pct=percent(gross),
            avg_cost_pct=None if gross is None or net is None else percent(gross - net),
            avg_net_pct=percent(net),
            win_rate_pct=pct(Decimal(sum(n > 0 for n in nets)) / len(nets)) if nets else None,
            total_return_pct=pct(equity[-1] / start - 1),
            benchmark_return_pct=pct(benchmark),
            total_gross_return_pct=pct(free.run.equity[-1] / start - 1),
            exposure_pct=pct(Decimal(sim.run.bars_in_position) / where.count),
            max_drawdown_pct=pct(largest_drop(equity)),
            benchmark_max_drawdown_pct=pct(largest_drop(hold)),
        ),
    )


def metrics_of(
    run: _Run, days: Sequence[Day], where: Stretch, request: BacktestRequest
) -> BacktestMetrics:
    # The equity is one point a day, whatever the bars were, so the Sharpe ratio is a daily one.
    daily = request.model_copy(update={"timeframe": "1Day"})
    return _metrics(run, daily).model_copy(
        update={
            "bars": sum(d.bars for d in days[where.lo : where.hi + 1]),
            "exposure_pct": pct(Decimal(run.bars_in_position) / where.count),
        }
    )


# --- the doubts ----------------------------------------------------------------------------------


def _error(values: Sequence[Decimal]) -> Decimal:
    """The squared standard error of an average."""
    middle = sum(values, Decimal(0)) / len(values)
    spread = sum(((v - middle) ** 2 for v in values), Decimal(0)) / (len(values) - 1)
    return spread / len(values)


def could_be_chance(picked: Sequence[Decimal], others: Sequence[Decimal]) -> bool:
    """Whether the picked ones' lead over the rest is under two standard errors (Welch)."""
    if len(picked) < 2 or len(others) < 2:
        return True
    lead = sum(picked, Decimal(0)) / len(picked) - sum(others, Decimal(0)) / len(others)
    return lead <= 2 * (_error(picked) + _error(others)).sqrt()


def lead_could_be_chance(leads: Sequence[Decimal]) -> bool:
    """The same bar for a lead measured month by month against the other side's same month."""
    if len(leads) < 2:
        return True
    return sum(leads, Decimal(0)) / len(leads) <= 2 * _error(leads).sqrt()


def timing_doubt(
    held: list[Decimal], out: list[Decimal], held_words: str, out_words: str
) -> str | None:
    """Whether the rule chose its time well: the moves it was there for against those it was not."""
    inside, outside = mean(held), mean(out)
    if inside is None or outside is None:
        return None
    figures = f"{percent(inside)}% on average against {percent(outside)}%"
    if inside <= outside:
        return f"The timing adds nothing: {held_words} did no better than {out_words}, {figures}."
    if could_be_chance(held, out):
        return (
            f"{held_words[0].upper()}{held_words[1:]} did better than {out_words}, {figures}, but "
            "by little enough that it could be chance."
        )
    return None


def edge_doubt(whole: StudySlice) -> str | None:
    gross, cost = whole.avg_gross_pct, whole.avg_cost_pct
    if gross is None or cost is None or gross > cost:
        return None
    return (
        f"The move does not cover its cost: the average trade moved {gross}% before costs, and "
        f"costs took {cost}%."
    )


def risk_lines(whole: StudySlice, against: str = "buy and hold") -> list[str]:
    """How much of the time the rule was in, and how far each side fell. Not doubts so much as
    what the two returns leave out: a rule in cash half the time was never carrying the same risk.
    """
    if whole.trades == 0:
        return []
    out = []
    if whole.exposure_pct is not None and whole.exposure_pct < ALWAYS_IN:
        out.append(
            f"It held shares on {whole.exposure_pct}% of the days and was in cash on the rest, "
            f"which earns nothing here. The other side, {against}, is always in, so the two did "
            "not carry the same risk."
        )
    out.append(
        f"The largest drop from a high was {whole.max_drawdown_pct}%, against "
        f"{whole.benchmark_max_drawdown_pct}% for {against}, measured at each day's close."
    )
    return out


def fill_note(request: BacktestRequest) -> str:
    return (
        f"Each fill is assumed to be {request.slippage_bps} bps worse than the price that printed."
    )


def skipped_note(sim: Sim) -> list[str]:
    if not sim.skipped:
        return []
    return [
        f"{_count(sim.skipped, 'signal')} skipped because the cash left could not buy one "
        "share. The averages per trade still count them."
    ]


def listed_note(trades: Sequence[BacktestTrade]) -> list[str]:
    if len(trades) <= MAX_TRADES:
        return []
    return [f"Only the last {MAX_TRADES} of {len(trades)} trades are listed."]


def data_doubts(days: Sequence[Day], request: BacktestRequest) -> list[str]:
    """What the prices themselves give a reason to doubt."""
    out = []
    if (days[0].day - request.start).days > 10:
        out.append(f"Prices begin on {said_date(days[0].day)}. Nothing before that was tested.")
    if (request.end - days[-1].day).days > 10:
        out.append(f"Prices end on {said_date(days[-1].day)}. Nothing after that was tested.")
    big = [
        days[i]
        for i in range(1, len(days))
        if abs(days[i].first_open / days[i - 1].last - 1) > BIG_MOVE
    ]
    if big:
        shown = ", ".join(said_date(d.day) for d in big[:5])
        shown += " and others" if len(big) > 5 else ""
        out.append(
            f"{_count(len(big), 'overnight move')} bigger than 15% ({shown}). Nothing was left "
            "out. Earnings can do that, and so can a split or spin-off the price source missed."
        )
    prices = [p for d in days for p in (d.first_open, d.last)]
    lowest = min(prices)
    step = Decimal(1).scaleb(min(p.as_tuple().exponent for p in prices))
    rounding = step / 2 / lowest
    if rounding > ROUGH_PRICE:
        out.append(
            f"Prices are rounded to ${step:f} and went as low as ${lowest}, so rounding alone "
            f"can be {percent(rounding)}% of a price. Results from the lowest prices are rough."
        )
    return out


def warm_up_note(length: int, begins: date) -> str:
    return (
        f"The {length}-day average needs {length} days of prices first, so the test begins on "
        f"{said_date(begins)}, for the rule and for buy and hold alike."
    )
