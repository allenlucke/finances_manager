"""Day studies: rules that need more of the day than a bar series gives (D-19), and the door every
study is run through.

``backtest.py`` walks one bar series and holds it in memory. These need extended-hours bars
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

**The dip in an uptrend** is the same trade taken only when the 3:45 price is above the average of
itself and the closes before it. That day's own close is not in the average, because at 3:45 it has
not happened.
"""

from __future__ import annotations

from datetime import datetime
from decimal import ROUND_HALF_UP, Decimal

from finances_ai.market.allocation import run_allocation
from finances_ai.market.backtest import PCT, BacktestError, _count, _thin, pct, standing_doubts
from finances_ai.market.daily_studies import run_daily
from finances_ai.market.history import SPACING, History, left_out
from finances_ai.market.rotation import run_rotation
from finances_ai.market.sessions import LONGEST_NORMAL_GAP, DayPrices, reduce_days
from finances_ai.market.strategies import catalog_entry, resolve_params
from finances_ai.market.study_money import (
    FAKE,
    FEWEST_DAYS,
    MAX_TRADES,
    NO_HELD_OUT,
    Plan,
    Scored,
    Stretch,
    Trip,
    average_net,
    by_year,
    could_be_chance,
    data_doubts,
    edge_doubt,
    fill_note,
    listed_note,
    mean,
    metrics_of,
    percent,
    risk_lines,
    said_date,
    score,
    skipped_note,
    split,
    timing_doubt,
    warm_up_note,
)
from finances_ai.market.universe import UNIVERSE
from finances_ai.models import BacktestRequest, BacktestResult
from finances_ai.study_models import DayCount, StudyReport, StudySlice, StudyUniverse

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


def _date(day: DayPrices) -> str:
    return said_date(day.day)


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


def ibs_dip(
    days: list[DayPrices], threshold: Decimal, average: int | None = None, first: int = 0
) -> Plan:
    """``average``: buy only above the average of that many days. Days before ``first`` are for
    the average alone and are neither traded nor counted."""
    plan = Plan()
    busy_until = 0
    for i in range(first, len(days)):
        day = days[i]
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
        if average is not None and not _above_average(days, i, average):
            plan.days["Below the threshold, but not above the average: did not buy"] += 1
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


def _above_average(days: list[DayPrices], i: int, length: int) -> bool:
    """As it stood at 3:45 pm: today's price then, and the closes of the days before."""
    late = days[i].late
    if late is None or i + 1 < length:
        return False
    total = sum((d.last for d in days[i + 1 - length : i]), late)
    return late > total / length


def _dip_moves(days: list[DayPrices], first: int, trips: list[Trip]) -> tuple[list, list]:
    """3:45 pm to 3:45 pm, for the days it was in and the days it was not."""
    bought = {t.entry_day for t in trips}
    held, out = [], []
    for i in range(first, len(days) - 1):
        now, then = days[i].late_open, days[i + 1].late_open
        if now is not None and then is not None:
            (held if i in bought else out).append(then / now - 1)
    return held, out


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


class Study:
    """One symbol's days and one request. Scores a list of trips over any stretch of the days."""

    def __init__(self, days: list[DayPrices], request: BacktestRequest) -> None:
        self.days = days
        self.request = request
        self.overnight = request.strategy == "close_overnight_agree"
        self.baseline = every_morning(days) if self.overnight else None

    def _bought(self, where: Stretch) -> tuple[int, Decimal] | None:
        """Buy and hold from the first moment the rule could have bought in this stretch."""
        first = max(where.lo, 1) if self.overnight else where.lo
        for i in range(first, where.hi + 1):
            price = self.days[i].open if self.overnight else self.days[i].late_open
            if price is not None:
                return i, price
        return None

    def score(self, trips: list[Trip], where: Stretch) -> Scored:
        inside = [t for t in trips if where.lo <= t.entry_day <= where.hi]
        return score(self.days, where, inside, self._bought(where), self.request)

    def slice(self, trips: list[Trip], where: Stretch) -> StudySlice:
        out = self.score(trips, where).slice
        if self.baseline is None:
            return out
        daily = [t for t in self.baseline if where.lo <= t.entry_day <= where.hi]
        return out.model_copy(
            update={
                "every_day_trades": len(daily),
                "every_day_avg_gross_pct": percent(mean([t.gross for t in daily])),
                "every_day_avg_net_pct": percent(average_net(daily, self.request)),
                "every_day_return_pct": self.score(self.baseline, where).slice.total_return_pct,
            }
        )


# --- the doubts ----------------------------------------------------------------------------------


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
    if others and could_be_chance([t.gross for t in trips], others):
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


def _dip_cautions(filtered: bool) -> list[str]:
    out = [
        "This edge is said to have faded after about 2010, and the prices here begin in 2016. "
        "This test cannot see the years the original post bragged about."
    ]
    if filtered:
        out.append(
            "The average was added to a rule already seen to lose to holding. A filter added after "
            "a loss is a second try, and a second try is easier to fool yourself with."
        )
    return out


# --- the study -----------------------------------------------------------------------------------


def _plan(days: list[DayPrices], kind: str, params: dict[str, Decimal]) -> Plan:
    if kind == "close_overnight_agree":
        return close_overnight_agree(days, int(params["close_reading"]), int(params["after_hours"]))
    if kind == "dip_in_uptrend":
        return ibs_dip(days, params["threshold"], int(params["average"]), _first(params))
    return ibs_dip(days, params["threshold"])


def _first(params: dict[str, Decimal]) -> int:
    """The first day there is an opinion: an average of N days exists on the Nth."""
    return int(params["average"]) - 1 if "average" in params else 0


def _rule(kind: str, params: dict[str, Decimal]) -> str:
    if kind == "close_overnight_agree":
        reading = CLOSE_WORDS[int(params["close_reading"])]
        after = AFTER_WORDS[int(params["after_hours"])]
        return (
            f"Buy the 9:30 am open and sell at 9:45 am when the move into the close ({reading}) "
            f"and the move after hours ({after}) are both up."
        )
    only = (
        f" and the price is above its {params['average']}-day average"
        if "average" in params
        else ""
    )
    return (
        f"Buy 15 minutes before the close when internal bar strength is below "
        f"{params['threshold']}{only}, and sell 15 minutes before the next close."
    )


def _readings(
    study: Study, plan: Plan, whole: Stretch, params: dict[str, Decimal]
) -> list[StudySlice]:
    if "average" in params:
        unfiltered = ibs_dip(study.days, params["threshold"], first=whole.lo).trips
        return [
            study.slice(plan.trips, Stretch("Only above the average", whole.lo, whole.hi)),
            study.slice(unfiltered, Stretch("Every dip, no average", whole.lo, whole.hi)),
        ]
    if not study.overnight:
        return []
    return [
        study.slice(
            close_overnight_agree(study.days, close, after).trips,
            Stretch(f"{close_words}, {after_words}".capitalize(), whole.lo, whole.hi),
        )
        for close, close_words in CLOSE_WORDS.items()
        for after, after_words in AFTER_WORDS.items()
    ]


def run_study(
    request: BacktestRequest, history: History, universe: StudyUniverse = UNIVERSE
) -> BacktestResult:
    """One study, on one symbol of a named list or on all of the list held together.

    A list other than the default is part of the question, so it is named in the result's settings.
    The default is not: results kept from before there were two have to stay the same question.
    """
    info = catalog_entry(request.strategy)
    if info.funds and universe.key != UNIVERSE.key:
        raise BacktestError(f"{info.label} always trades its own funds, so it takes no list.")
    if universe.key == UNIVERSE.key:
        return _run(request, history, universe)
    if request.symbol not in universe.symbols:
        raise BacktestError(f"{request.symbol} is not on the list {universe.key}.")
    result = _run(request, history, universe)
    study = result.study.model_copy(update={"universe": universe.key})
    warnings = result.warnings
    if study.portfolio is None:
        # A portfolio has said it already, before anything else.
        study.cautions = [*study.cautions, universe.caution]
        warnings = [*warnings, universe.caution]
    return result.model_copy(
        update={
            "params": {**result.params, "universe": universe.key},
            "study": study,
            "warnings": warnings,
        }
    )


def _run(request: BacktestRequest, history: History, universe: StudyUniverse) -> BacktestResult:
    params = resolve_params(request.strategy, request.params)
    info = catalog_entry(request.strategy)
    if not info.study:
        raise BacktestError(f"{info.label} runs as a backtest, not a study.")
    if request.end < request.start:
        raise BacktestError("The end date is before the start date")
    if info.timeframe is not None:
        if request.timeframe != info.timeframe:
            raise BacktestError(f"{info.label} reads {info.timeframe} bars.")
        if info.funds:
            return run_allocation(request, params, history)
        if info.portfolio:
            return run_rotation(request, params, history, universe)
        return run_daily(request, params, history)
    if request.timeframe not in SPACING:
        raise BacktestError(
            f"{info.label} reads {', '.join(SPACING)} bars. 15Min gives the same prices as 1Min "
            "with far fewer requests."
        )
    spacing = SPACING[request.timeframe]
    days = list(
        reduce_days(
            history.pages(request.symbol, request.timeframe, request.start, request.end), spacing
        )
    )
    first = _first(params)
    if len(days) < first + FEWEST_DAYS:
        raise BacktestError(
            f"Only {_count(len(days), 'trading day')} of bars for {request.symbol} between "
            f"{request.start} and {request.end}; {info.label} needs at least {first + FEWEST_DAYS}."
        )

    study = Study(days, request)
    plan = _plan(days, request.strategy, params)
    whole = Stretch("Whole period", first, len(days) - 1)
    sim = study.score(plan.trips, whole).sim
    metrics = metrics_of(sim.run, days, whole, request)
    summary = study.slice(plan.trips, whole)

    warnings: list[str] = [FAKE] if history.name == "fake" else []
    if study.baseline is not None:
        warnings += signal_doubts(summary, plan.trips, study.baseline)
    elif doubt := timing_doubt(
        *_dip_moves(days, first, plan.trips),
        "the days it held",
        "the days it sat out",
    ):
        warnings.append(doubt)
    if doubt := edge_doubt(summary):
        warnings.append(doubt)

    parts: list[Stretch] = []
    if request.out_of_sample_fraction > 0:
        parts = split(first, len(days) - 1, request.out_of_sample_fraction)
        if not parts:
            warnings.append(NO_HELD_OUT)
    scored = [
        metrics_of(study.score(plan.trips, part).sim.run, days, part, request) for part in parts
    ]
    in_sample, out_of_sample = scored or (None, None)
    warnings += standing_doubts(metrics, in_sample, out_of_sample, request)
    warnings += risk_lines(summary)

    cautions = [] if study.overnight else _dip_cautions("average" in params)
    if study.overnight:
        warnings.append(
            f"{fill_note(request)} The open is the worst moment of the day for that, so real "
            "fills there may cost more."
        )
    else:
        warnings.append(fill_note(request))
    warnings += cautions + skipped_note(sim)
    if first:
        warnings.append(warm_up_note(first + 1, days[first].day))
    warnings += data_doubts(days, request) + left_out(history) + listed_note(sim.run.trades)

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
        equity_curve=_thin([days[first].first_ts, *(d.ts for d in days[first:])], sim.run.equity),
        trades=sim.run.trades[-MAX_TRADES:],
        warnings=warnings,
        study=StudyReport(
            rule=_rule(request.strategy, params),
            slippage_bps=request.slippage_bps,
            commission_per_order=request.commission_per_order,
            whole=summary,
            in_sample=study.slice(plan.trips, parts[0]) if parts else None,
            out_of_sample=study.slice(plan.trips, parts[1]) if parts else None,
            years=[study.slice(plan.trips, year) for year in by_year(days, first)],
            readings=_readings(study, plan, whole, params),
            days=[DayCount(label=k, days=n) for k, n in plan.days.most_common()],
            handling=_handling(days, study.overnight, spacing, history.name),
            cautions=cautions,
            requests=history.requests,
        ),
    )
