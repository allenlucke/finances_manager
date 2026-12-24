"""Day studies: two rules that need more of the day than a bar series gives (D-19).

``backtest.py`` walks one bar series and holds it in memory. These two need extended-hours bars
over ten years, so the days are reduced first (``sessions.py``) and each rule reads only the
reduced day. Everything else is the same claim made the same way: a decision fills at the *next*
bar's open, every fill pays slippage and commission through the backtester's own ``_fill_price``,
shares are whole, buy and hold over the same days pays the same costs, the last part of the period
is scored apart, and the warnings come first.

**Close and overnight agree.** The decision for a morning is made on the last pre-market bar and
uses nothing stamped 9:30 or later. It fills at the 9:30 open. The exit is decided on the bar
that ends at 9:45 and fills at the 9:45 open. As with the opening-range breakout, the exit is
decided one bar before it fills.

**Buy the dip.** Internal bar strength is (price - low) / (high - low). The post it comes from buys
at the close using the close, which nobody can do. Here it is read at 3:45 pm from the bars
that have finished, and fills at the next bar's open. The exit is the same time a session later.

Each rule becomes a list of round trips, and one function turns round trips into money, for the
rule, for its baseline and for its other readings, so no comparison is made with two pencils.
"""

from __future__ import annotations

from collections import Counter
from dataclasses import dataclass, field
from datetime import datetime
from decimal import ROUND_HALF_UP, Decimal
from itertools import groupby

from finances_ai.market.backtest import (
    PCT,
    BacktestError,
    _count,
    _fill_price,
    _metrics,
    _Run,
    _thin,
    pct,
    standing_doubts,
)
from finances_ai.market.history import SPACING, History, left_out
from finances_ai.market.sessions import LONGEST_NORMAL_GAP, DayPrices, reduce_days
from finances_ai.market.strategies import catalog_entry, resolve_params
from finances_ai.models import BacktestMetrics, BacktestRequest, BacktestResult, BacktestTrade
from finances_ai.study_models import DayCount, StudyReport, StudySlice

THOUSANDTH = Decimal("0.001")
# Fifty symbols are kept at a time, so each keeps fewer trades than a single backtest does.
MAX_TRADES = 100
FEWEST_DAYS = 3
# Fewer days than this is not a period worth scoring by itself.
FEWEST_HELD_OUT = 20
BIG_MOVE = Decimal("0.15")
ROUGH_PRICE = Decimal("0.0005")

WHOLE_SESSION, LAST_HOUR = 1, 2
THROUGH_MORNING, EVENING_ONLY = 1, 2
CLOSE_WORDS = {
    WHOLE_SESSION: "whole session",
    LAST_HOUR: "last hour",
}
AFTER_WORDS = {
    THROUGH_MORNING: "through the next morning",
    EVENING_ONLY: "that evening only",
}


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

    @property
    def gross(self) -> Decimal:
        return self.exit / self.entry - 1


@dataclass
class Plan:
    """What a rule would have done, and what every day was."""

    trips: list[Trip] = field(default_factory=list)
    days: Counter = field(default_factory=Counter)


def _date(at: datetime | DayPrices) -> str:
    day = at.day if isinstance(at, DayPrices) else at
    return f"{day:%b} {day.day}, {day.year}"


def _move(ratio: Decimal) -> str:
    return f"{'up' if ratio > 0 else 'down'} {abs(pct(ratio))}%"


# --- close and overnight agree -------------------------------------------------------------------


def _morning(days: list[DayPrices], i: int, reason: str) -> Trip | None:
    """Buy this day's 9:30 open, sell at 9:45. None when there was no 9:30 open to buy."""
    day = days[i]
    if day.open is None or day.open_ts is None:
        return None
    if day.exit is not None and day.exit_ts is not None:
        return Trip(i, i, day.open, day.exit, day.open_ts, day.exit_ts, reason, "9:45 am")
    if i + 1 == len(days):
        return None
    # Trading stopped before 9:45 and did not come back that day. The shares are still held, so
    # they are sold at the first chance there was.
    late = days[i + 1]
    return Trip(
        i, i + 1, day.open, late.first_open, day.open_ts, late.first_ts, reason,
        "no trading at 9:45 am; sold at the next open",
    )  # fmt: skip


def _follows(days: list[DayPrices], i: int) -> bool:
    return i > 0 and days[i].day - days[i - 1].day <= LONGEST_NORMAL_GAP


def close_overnight_agree(days: list[DayPrices], close_reading: int, after_hours: int) -> Plan:
    plan = Plan()
    for i, day in enumerate(days):
        if not _follows(days, i):
            plan.days["No session just before it to read"] += 1
            continue
        before = days[i - 1]
        since = before.open if close_reading == WHOLE_SESSION else before.hour_before_close
        after = before.evening
        if after_hours == THROUGH_MORNING and day.pre_market is not None:
            after = day.pre_market
        if since is None or before.close is None:
            plan.days["A price was missing the day before, so no signal"] += 1
            continue
        if after is None:
            plan.days["Nothing traded after hours, so no signal"] += 1
            continue
        into_close = before.close / since - 1
        overnight = after / before.close - 1
        if into_close > 0 and overnight > 0:
            reason = (
                f"{_move(into_close)} into the close of {_date(before)}, "
                f"{_move(overnight)} after hours"
            )
            trip = _morning(days, i, reason)
            if trip is None:
                plan.days["Both up, but it could not be bought at 9:30 am"] += 1
            else:
                plan.trips.append(trip)
                plan.days["Both up: bought"] += 1
        elif into_close < 0 and overnight < 0:
            plan.days["Both down: did nothing"] += 1
        else:
            plan.days["Did not agree: did nothing"] += 1
    return plan


def every_morning(days: list[DayPrices]) -> list[Trip]:
    """The same trade with no signal: every day there was an open to buy, after the first."""
    trips = (_morning(days, i, "every day") for i in range(1, len(days)))
    return [t for t in trips if t is not None]


# --- buy the dip ---------------------------------------------------------------------------------


def ibs_dip(days: list[DayPrices], threshold: Decimal) -> Plan:
    plan = Plan()
    busy_until = 0
    for i, day in enumerate(days):
        if day.late is None or day.late_high is None or day.late_low is None:
            plan.days["Part of the day was missing, so no signal"] += 1
            continue
        if day.late_high == day.late_low:
            plan.days["The high was the low, so no signal"] += 1
            continue
        strength = (day.late - day.late_low) / (day.late_high - day.late_low)
        if strength >= threshold:
            plan.days["Not below the threshold: did not buy"] += 1
            continue
        if i < busy_until:
            plan.days["Below the threshold, but still holding"] += 1
            continue
        if day.late_open is None or day.late_open_ts is None:
            plan.days["Below the threshold, but nothing traded after the signal"] += 1
            continue
        sale = _next_late_sale(days, i)
        if sale is None:
            plan.days["Below the threshold on the last day, with no next day to sell on"] += 1
            continue
        exit_day, price, at, why = sale
        plan.trips.append(
            Trip(
                i,
                exit_day,
                day.late_open,
                price,
                day.late_open_ts,
                at,
                f"internal bar strength {strength.quantize(PCT, ROUND_HALF_UP)}",
                why,
            )
        )
        plan.days["Below the threshold: bought"] += 1
        busy_until = exit_day
    return plan


def _next_late_sale(days: list[DayPrices], i: int) -> tuple[int, Decimal, datetime, str] | None:
    """15 minutes before the next close, or the first chance after it if nothing traded then."""
    if i + 1 == len(days):
        return None
    following = days[i + 1]
    if following.late_open is not None and following.late_open_ts is not None:
        return i + 1, following.late_open, following.late_open_ts, "held one day"
    if i + 2 == len(days):
        return None
    later = days[i + 2]
    return i + 2, later.first_open, later.first_ts, "no trading at the exit; sold at the next open"


# --- round trips into money ----------------------------------------------------------------------


@dataclass
class _Sim:
    run: _Run
    skipped: int


def _simulate(
    days: list[DayPrices],
    lo: int,
    hi: int,
    trips: list[Trip],
    benchmark: Decimal,
    request: BacktestRequest,
) -> _Sim:
    """All the cash into each trip in turn, whole shares, marked at each session's last trade.

    ``trips`` are those entered on days ``lo`` to ``hi``. One entered on the last of them may end
    after it; its result belongs to the stretch it was entered in. The curve opens with the
    starting cash, so a loss on the first day counts as a drawdown.
    """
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
        sold = _fill_price(trip.exit, "sell", request.slippage_bps)
        quantity = int((cash - commission) / bought)
        if quantity <= 0:
            skipped += 1
            continue
        basis = quantity * bought + commission
        cash -= basis
        mark_before(trip.exit_day, quantity)
        proceeds = quantity * sold - commission
        cash += proceeds
        held_days += max(1, trip.exit_day - trip.entry_day)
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
                same_day=trip.entry_day == trip.exit_day,
            )
        )
    mark_before(hi + 1, 0)
    if trips and trips[-1].exit_day > hi:
        equity[-1] = cash
    return _Sim(_Run(equity, trades, held_days, benchmark, open_at_end=False), skipped)


def _buy_and_hold(price: Decimal | None, last: Decimal, request: BacktestRequest) -> Decimal:
    """The backtester's benchmark: one buy with the same costs, marked at the last trade."""
    if price is None:
        return Decimal(0)
    bought = _fill_price(price, "buy", request.slippage_bps)
    held = int((request.initial_cash - request.commission_per_order) / bought)
    if held <= 0:
        return Decimal(0)
    spent = held * bought + request.commission_per_order
    return (request.initial_cash - spent + held * last) / request.initial_cash - 1


def _mean(values: list[Decimal]) -> Decimal | None:
    return sum(values, Decimal(0)) / len(values) if values else None


def _percent(ratio: Decimal | None) -> Decimal | None:
    return None if ratio is None else (ratio * 100).quantize(THOUSANDTH, ROUND_HALF_UP)


def _net(trip: Trip, request: BacktestRequest) -> Decimal:
    """What a trip returned after costs, sized at the starting cash.

    Not read off the simulated trades: those shrink or grow with the account, and an average over
    them would weigh a year by how the years before it went.
    """
    bought = _fill_price(trip.entry, "buy", request.slippage_bps)
    sold = _fill_price(trip.exit, "sell", request.slippage_bps)
    shares = max(1, int((request.initial_cash - request.commission_per_order) / bought))
    basis = shares * bought + request.commission_per_order
    return (shares * sold - request.commission_per_order) / basis - 1


@dataclass(frozen=True)
class Stretch:
    """A label and the days it covers, first and last, both included."""

    label: str
    lo: int
    hi: int


class Study:
    """One symbol's days and one request. Scores a list of trips over any stretch of the days."""

    def __init__(self, days: list[DayPrices], request: BacktestRequest) -> None:
        self.days = days
        self.request = request
        self.overnight = request.strategy == "close_overnight_agree"
        self.baseline = every_morning(days) if self.overnight else None

    def benchmark(self, where: Stretch) -> Decimal:
        """Buy and hold from the first moment the rule could have bought in this stretch."""
        first = max(where.lo, 1) if self.overnight else where.lo
        for day in self.days[first : where.hi + 1]:
            price = day.open if self.overnight else day.late_open
            if price is not None:
                return _buy_and_hold(price, self.days[where.hi].last, self.request)
        return Decimal(0)

    def simulate(self, trips: list[Trip], where: Stretch) -> _Sim:
        inside = [t for t in trips if where.lo <= t.entry_day <= where.hi]
        return _simulate(self.days, where.lo, where.hi, inside, self.benchmark(where), self.request)

    def metrics(self, sim: _Sim, where: Stretch) -> BacktestMetrics:
        # The equity is one point a day, whatever the bars were, so the Sharpe ratio is a daily one.
        daily = self.request.model_copy(update={"timeframe": "1Day"})
        count = where.hi - where.lo + 1
        return _metrics(sim.run, daily).model_copy(
            update={
                "bars": sum(d.bars for d in self.days[where.lo : where.hi + 1]),
                "exposure_pct": pct(Decimal(sim.run.bars_in_position) / count),
            }
        )

    def slice(self, trips: list[Trip], where: Stretch) -> StudySlice:
        inside = [t for t in trips if where.lo <= t.entry_day <= where.hi]
        gross = _mean([t.gross for t in inside])
        nets = [_net(t, self.request) for t in inside]
        net = _mean(nets)
        equity = self.simulate(trips, where).run.equity
        out = StudySlice(
            label=where.label,
            days=where.hi - where.lo + 1,
            trades=len(inside),
            avg_gross_pct=_percent(gross),
            avg_cost_pct=None if gross is None or net is None else _percent(gross - net),
            avg_net_pct=_percent(net),
            win_rate_pct=pct(Decimal(sum(n > 0 for n in nets)) / len(nets)) if nets else None,
            total_return_pct=pct(equity[-1] / self.request.initial_cash - 1),
            benchmark_return_pct=pct(self.benchmark(where)),
        )
        if self.baseline is None:
            return out
        daily = [t for t in self.baseline if where.lo <= t.entry_day <= where.hi]
        equity = self.simulate(self.baseline, where).run.equity
        return out.model_copy(
            update={
                "every_day_trades": len(daily),
                "every_day_avg_gross_pct": _percent(_mean([t.gross for t in daily])),
                "every_day_avg_net_pct": _percent(_mean([_net(t, self.request) for t in daily])),
                "every_day_return_pct": pct(equity[-1] / self.request.initial_cash - 1),
            }
        )


# --- the doubts ----------------------------------------------------------------------------------


def _could_be_chance(picked: list[Decimal], others: list[Decimal]) -> bool:
    """Whether the picked mornings' lead over the rest is under two standard errors (Welch)."""
    if len(picked) < 2 or len(others) < 2:
        return True

    def error(values: list[Decimal]) -> Decimal:
        mean = sum(values, Decimal(0)) / len(values)
        spread = sum(((v - mean) ** 2 for v in values), Decimal(0)) / (len(values) - 1)
        return spread / len(values)

    lead = sum(picked, Decimal(0)) / len(picked) - sum(others, Decimal(0)) / len(others)
    return lead <= 2 * (error(picked) + error(others)).sqrt()


def signal_doubts(whole: StudySlice, trips: list[Trip], baseline: list[Trip]) -> list[str]:
    """The overnight rule against buying every morning. A rule that trades less loses less to
    costs, so the total return alone would flatter it: the average trade is what is compared."""
    if not trips or whole.avg_net_pct is None or whole.every_day_avg_net_pct is None:
        return []
    out = []
    if whole.avg_net_pct <= whole.every_day_avg_net_pct:
        out.append(
            f"The signal adds nothing: its trades averaged {whole.avg_net_pct}% after costs, and "
            f"buying every morning with no signal averaged {whole.every_day_avg_net_pct}%."
        )
        return out
    chosen = {t.entry_day for t in trips}
    others = [t.gross for t in baseline if t.entry_day not in chosen]
    if others and _could_be_chance([t.gross for t in trips], others):
        out.append(
            "The mornings the signal picked did better than the mornings it skipped, but by "
            "little enough that it could be chance."
        )
    if (
        whole.every_day_return_pct is not None
        and whole.total_return_pct <= whole.every_day_return_pct
    ):
        out.append(
            f"Buying every morning with no signal made more in total: {whole.every_day_return_pct}"
            f"% against {whole.total_return_pct}%."
        )
    return out


def edge_doubt(whole: StudySlice) -> str | None:
    gross, cost = whole.avg_gross_pct, whole.avg_cost_pct
    if gross is None or cost is None or gross > cost:
        return None
    return (
        f"The move does not cover its cost: the average trade moved {gross}% before costs, and "
        f"costs took {cost}%."
    )


def data_doubts(days: list[DayPrices], request: BacktestRequest) -> list[str]:
    """What the prices themselves give a reason to doubt."""
    out = []
    if (days[0].day - request.start).days > 10:
        out.append(f"Prices begin on {_date(days[0])}. Nothing before that was tested.")
    if (request.end - days[-1].day).days > 10:
        out.append(f"Prices end on {_date(days[-1])}. Nothing after that was tested.")
    big = [
        days[i]
        for i in range(1, len(days))
        if abs(days[i].first_open / days[i - 1].last - 1) > BIG_MOVE
    ]
    if big:
        shown = ", ".join(_date(d) for d in big[:5]) + (" and others" if len(big) > 5 else "")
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
            f"can be {_percent(rounding)}% of a price. Results from the lowest prices are rough."
        )
    return out


def _handling(days: list[DayPrices], overnight: bool, spacing: int, provider: str) -> list[str]:
    half = sum(d.half_day for d in days)
    out = [
        f"{spacing}-minute bars from 4:00 am to 8:00 pm New York time"
        + (", from all US exchanges (the SIP feed)." if provider == "alpaca" else "."),
        "Prices are adjusted for splits, dividends and spin-offs, for the strategy and for buy "
        "and hold alike. So an old price is not what a share sold for that day.",
        "The price at a time is the last trade before it, if one came in the 15 minutes before. "
        "Otherwise there is no price and no signal.",
    ]
    if overnight:
        out += [
            "The 9:30 am price is the first trade of the regular session, which may not be the "
            "opening auction. The closing auction prints just after 4:00 pm, so it counts as "
            "after hours.",
            f"On a half day the close is 1:00 pm and the last hour starts at noon. "
            f"{_count(half, 'half day')} in this period.",
            "A morning more than four days after the session before it gets no signal, because "
            "days are missing.",
        ]
    else:
        out += [
            f"On a half day the signal and the sale are at 12:45 pm. "
            f"{_count(half, 'half day')} in this period.",
            "When the day after a buy is also below the threshold, the shares are sold and bought "
            "again and pay both costs. A person would just keep them.",
        ]
    return out


# --- the study -----------------------------------------------------------------------------------


def _plan(days: list[DayPrices], kind: str, params: dict[str, Decimal]) -> Plan:
    if kind == "close_overnight_agree":
        return close_overnight_agree(days, int(params["close_reading"]), int(params["after_hours"]))
    return ibs_dip(days, params["threshold"])


def _rule(kind: str, params: dict[str, Decimal]) -> str:
    if kind == "close_overnight_agree":
        reading = CLOSE_WORDS[int(params["close_reading"])]
        after = AFTER_WORDS[int(params["after_hours"])]
        return (
            f"Buy the 9:30 am open and sell at 9:45 am when the move into the close ({reading}) "
            f"and the move after hours ({after}) are both up."
        )
    return (
        f"Buy 15 minutes before the close when internal bar strength is below "
        f"{params['threshold']}, and sell 15 minutes before the next close."
    )


def _readings(study: Study, whole: Stretch) -> list[StudySlice]:
    return [
        study.slice(
            close_overnight_agree(study.days, close, after).trips,
            Stretch(f"{close_words}, {after_words}".capitalize(), whole.lo, whole.hi),
        )
        for close, close_words in CLOSE_WORDS.items()
        for after, after_words in AFTER_WORDS.items()
    ]


def run_study(request: BacktestRequest, history: History) -> BacktestResult:
    params = resolve_params(request.strategy, request.params)
    info = catalog_entry(request.strategy)
    if not info.study:
        raise BacktestError(f"{info.label} runs as a backtest, not a study.")
    if request.timeframe not in SPACING:
        raise BacktestError(
            f"{info.label} reads {', '.join(SPACING)} bars. 15Min gives the same prices as 1Min "
            "with far fewer requests."
        )
    if request.end < request.start:
        raise BacktestError("The end date is before the start date")
    spacing = SPACING[request.timeframe]
    days = list(
        reduce_days(
            history.pages(request.symbol, request.timeframe, request.start, request.end), spacing
        )
    )
    if len(days) < FEWEST_DAYS:
        raise BacktestError(
            f"Only {_count(len(days), 'trading day')} of bars for {request.symbol} between "
            f"{request.start} and {request.end}; {info.label} needs at least {FEWEST_DAYS}."
        )

    study = Study(days, request)
    plan = _plan(days, request.strategy, params)
    whole = Stretch("Whole period", 0, len(days) - 1)
    sim = study.simulate(plan.trips, whole)
    metrics = study.metrics(sim, whole)
    summary = study.slice(plan.trips, whole)

    warnings: list[str] = []
    if history.name == "fake":
        warnings.append(
            "These bars are fake: a deterministic random walk from the fake provider. The result "
            "says nothing about any market."
        )
    if study.baseline is not None:
        warnings += signal_doubts(summary, plan.trips, study.baseline)
    if doubt := edge_doubt(summary):
        warnings.append(doubt)

    parts: list[Stretch] = []
    if request.out_of_sample_fraction > 0:
        split = int(len(days) * (1 - request.out_of_sample_fraction))
        if min(split, len(days) - split) >= FEWEST_HELD_OUT:
            parts = [
                Stretch("In sample", 0, split - 1),
                Stretch("Out of sample", split, len(days) - 1),
            ]
        else:
            warnings.append("Too few days to hold back an out-of-sample part; none was.")
    scored = [study.metrics(study.simulate(plan.trips, part), part) for part in parts]
    in_sample, out_of_sample = scored or (None, None)
    warnings += standing_doubts(metrics, in_sample, out_of_sample, request)

    if study.overnight:
        warnings.append(
            f"Each fill is assumed to be {request.slippage_bps} bps worse than the price that "
            "printed. The open is the worst moment of the day for that, so real fills there may "
            "cost more."
        )
    else:
        warnings.append(
            f"Each fill is assumed to be {request.slippage_bps} bps worse than the price that "
            "printed."
        )
        warnings.append(
            "This edge is said to have faded after about 2010, and the prices here begin in 2016. "
            "This test cannot see the years the original post bragged about."
        )
    if sim.skipped:
        warnings.append(
            f"{_count(sim.skipped, 'signal')} skipped because the cash left could not buy one "
            "share. The averages per trade still count them."
        )
    warnings += data_doubts(days, request) + left_out(history)
    if len(sim.run.trades) > MAX_TRADES:
        warnings.append(f"Only the last {MAX_TRADES} of {len(sim.run.trades)} trades are listed.")

    by_year = [
        Stretch(str(year), group[0], group[-1])
        for year, found in groupby(range(len(days)), key=lambda i: days[i].day.year)
        if (group := list(found))
    ]
    return BacktestResult(
        provider=history.name,
        strategy=request.strategy,
        params=params,
        symbol=request.symbol,
        timeframe=request.timeframe,
        start=request.start,
        end=request.end,
        metrics=metrics,
        in_sample=in_sample,
        out_of_sample=out_of_sample,
        # The first point is the starting cash, before any day.
        equity_curve=_thin([days[0].first_ts, *(d.ts for d in days)], sim.run.equity),
        trades=sim.run.trades[-MAX_TRADES:],
        warnings=warnings,
        study=StudyReport(
            rule=_rule(request.strategy, params),
            slippage_bps=request.slippage_bps,
            commission_per_order=request.commission_per_order,
            whole=summary,
            in_sample=study.slice(plan.trips, parts[0]) if parts else None,
            out_of_sample=study.slice(plan.trips, parts[1]) if parts else None,
            years=[study.slice(plan.trips, year) for year in by_year],
            readings=_readings(study, whole) if study.overnight else [],
            days=[DayCount(label=k, days=n) for k, n in plan.days.most_common()],
            handling=_handling(days, study.overnight, spacing, history.name),
            requests=history.requests,
        ),
    )
