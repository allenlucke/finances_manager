"""Studies that read one bar a day (D-19): a pullback, the night, the turn of the month, a trend.

**What a rule may know.** A decision that reads a close is made after it and fills at the next
open, as everywhere. Two rules trade at a close, and neither reads that close to decide: the
overnight rule buys every one, and the turn of the month goes by the exchange's calendar, which is
published years ahead. A person does that with an order for the close, sent before it.

**Spans.** A rule becomes a list of ``Span``: held from one moment to another. A moment is a
number, twice the day's index at its open and one more at its close, so moments compare and
"between" is arithmetic. A part of the period, or a year, starts fresh: whatever the rule was
already holding is bought at that part's first moment, exactly when buy and hold buys, and what is
still held at its end is valued at the last close, exactly as buy and hold is. A holding that lasts
years is therefore scored in each of them, and not only in the one it was bought in.
"""

from __future__ import annotations

from collections import Counter
from collections.abc import Iterable
from dataclasses import dataclass, field
from datetime import date, datetime
from decimal import Decimal

from finances_ai.market.backtest import (
    DAY_TRADE_NOTE,
    BacktestError,
    _count,
    _thin,
    standing_doubts,
)
from finances_ai.market.history import History, left_out
from finances_ai.market.sessions import OPEN_MINUTE, close_minute, moment
from finances_ai.market.strategies import NEW_YORK, catalog_entry, rsi, sma
from finances_ai.market.study_money import (
    FAKE,
    MAX_TRADES,
    NO_HELD_OUT,
    Scored,
    Stretch,
    Trip,
    by_year,
    data_doubts,
    edge_doubt,
    fill_note,
    listed_note,
    metrics_of,
    risk_lines,
    score,
    skipped_note,
    split,
    timing_doubt,
    warm_up_note,
)
from finances_ai.market.trading_days import trading_days
from finances_ai.models import BacktestRequest, BacktestResult, Bar
from finances_ai.study_models import DayCount, StudyReport, StudySlice

# Fewer days than this after the averages are filled is nothing to score.
FEWEST_SCORED = 2
HELD = "Held the shares"
IN_CASH = "In cash"


@dataclass(frozen=True)
class DailyBar:
    """One regular session. The moments are the session's own, half days included."""

    day: date
    first_open: Decimal
    last: Decimal
    first_ts: datetime
    ts: datetime
    bars: int = 1


def daily_bars(pages: Iterable[list[Bar]]) -> list[DailyBar]:
    out = []
    for page in pages:
        for bar in page:
            day = bar.ts.astimezone(NEW_YORK).date()
            out.append(
                DailyBar(
                    day,
                    bar.open,
                    bar.close,
                    moment(day, OPEN_MINUTE),
                    moment(day, close_minute(day)),
                )
            )
    return out


def at_open(i: int) -> int:
    return 2 * i


def at_close(i: int) -> int:
    return 2 * i + 1


@dataclass(frozen=True)
class Span:
    start: int
    end: int | None  # None: never sold
    reason_in: str
    reason_out: str = ""

    def covers(self, a: int, b: int) -> bool:
        return self.start <= a and (self.end is None or self.end >= b)


@dataclass
class DailyPlan:
    spans: list[Span]
    # The first day scored. Everything before it only fills the averages.
    first: int
    # Buys at the close before ``first`` and not at its open, and so does buy and hold.
    from_close: bool = False
    days: Counter = field(default_factory=Counter)
    # What the prices kept the rule from doing.
    notes: list[str] = field(default_factory=list)


# --- the rules -----------------------------------------------------------------------------------


def rsi2_reversion(bars: list[DailyBar], params: dict[str, Decimal]) -> DailyPlan:
    closes = [b.last for b in bars]
    period, level = int(params["period"]), params["oversold"]
    weak = rsi(closes, period)
    long = sma(closes, int(params["average"]))
    short = sma(closes, int(params["exit_average"]))
    first = max(int(params["average"]), int(params["exit_average"]), period + 1)
    plan = DailyPlan([], first)
    entered: Span | None = None
    for i in range(first - 1, len(bars)):
        label = "No signal"
        if entered is not None:
            label = HELD
            if closes[i] > short[i] and i + 1 < len(bars):
                why = f"closed above its {params['exit_average']}-day average"
                plan.spans.append(Span(entered.start, at_open(i + 1), entered.reason_in, why))
                entered = None
        elif weak[i] < level:
            if closes[i] <= long[i]:
                label = "Pulled back, but not above the long average: did not buy"
            elif i + 1 == len(bars):
                label = "Pulled back on the last day, with no next open to buy at"
            else:
                label = "Pulled back: bought at the next open"
                entered = Span(at_open(i + 1), None, f"{period}-day RSI {weak[i]:.1f}")
        if i >= first:
            plan.days[label] += 1
    if entered is not None:
        plan.spans.append(entered)
    return plan


def overnight_hold(bars: list[DailyBar], params: dict[str, Decimal]) -> DailyPlan:
    nights = len(bars) - 1
    spans = [Span(at_close(i), at_open(i + 1), "every close", "next open") for i in range(nights)]
    return DailyPlan(spans, 1, True, Counter({"Held the night before, sold at the open": nights}))


def daytime_hold(bars: list[DailyBar]) -> list[Span]:
    """The mirror: every open to the same day's close, over the days the nights lead into."""
    return [Span(at_open(i), at_close(i), "every open", "same close") for i in range(1, len(bars))]


def turn_of_month(bars: list[DailyBar], params: dict[str, Decimal]) -> DailyPlan:
    index = {b.day: i for i, b in enumerate(bars)}
    nth = int(params["days_in"])
    plan = DailyPlan([], 1, True)
    missed = 0
    month = bars[0].day.replace(day=1)
    while month <= bars[-1].day:
        following = _next_month(month)
        last = _sessions(month, following)[-1]
        out = _sessions(following, _next_month(following))[nth - 1]
        month = following
        if not bars[0].day <= last <= bars[-1].day:
            continue
        bought = index.get(last)
        if bought is None:
            missed += 1
        elif bought + 1 < len(bars):
            end, why = _leave(bars, index, out, nth)
            plan.spans.append(Span(at_close(bought), end, "last trading day of the month", why))
    if missed:
        plan.notes.append(
            f"There was no price on the last trading day of {_count(missed, 'month')}, so nothing "
            "was bought then."
        )
    _held_or_not(plan, len(bars))
    return plan


def _leave(
    bars: list[DailyBar], index: dict[date, int], out: date, nth: int
) -> tuple[int | None, str]:
    if out in index:
        return at_close(index[out]), f"trading day {nth} of the month"
    late = next((i for i, b in enumerate(bars) if b.day > out), None)
    if late is None:
        return None, ""
    return at_open(late), f"no price on trading day {nth}; sold at the next open"


def _next_month(first: date) -> date:
    return date(first.year + first.month // 12, first.month % 12 + 1, 1)


def _sessions(first: date, following: date) -> list[date]:
    return [d for d in trading_days(first, following) if d < following]


def trend_200(bars: list[DailyBar], params: dict[str, Decimal]) -> DailyPlan:
    length = int(params["average"])
    closes = [b.last for b in bars]
    average = sma(closes, length)
    # Which bar was a month's last is known before the next open, where the decision fills.
    looks = [
        i for i in range(length - 1, len(bars) - 1) if bars[i].day.month != bars[i + 1].day.month
    ]
    plan = DailyPlan([], looks[0] + 1 if looks else len(bars))
    entered: Span | None = None
    for i in looks:
        above = closes[i] > average[i]
        if above and entered is None:
            entered = Span(at_open(i + 1), None, f"month ended above its {length}-day average")
        elif not above and entered is not None:
            why = f"month ended at or below its {length}-day average"
            plan.spans.append(Span(entered.start, at_open(i + 1), entered.reason_in, why))
            entered = None
    if entered is not None:
        plan.spans.append(entered)
    _held_or_not(plan, len(bars))
    return plan


def _held_or_not(plan: DailyPlan, count: int) -> None:
    for i in range(plan.first, count):
        held = any(s.covers(at_close(i) - 1, at_close(i)) for s in plan.spans)
        plan.days[HELD if held else IN_CASH] += 1


RULES = {
    "rsi2_reversion": rsi2_reversion,
    "overnight_hold": overnight_hold,
    "turn_of_month": turn_of_month,
    "trend_200": trend_200,
}


# --- one symbol's study --------------------------------------------------------------------------


class DailyStudy:
    def __init__(self, bars: list[DailyBar], request: BacktestRequest, plan: DailyPlan) -> None:
        self.bars = bars
        self.request = request
        self.plan = plan

    def _anchor(self, where: Stretch) -> int:
        """The first moment anything can be bought in a stretch, by the rule or to hold."""
        return at_close(where.lo - 1) if self.plan.from_close else at_open(where.lo)

    def _price(self, at: int) -> Decimal:
        bar = self.bars[at // 2]
        return bar.last if at % 2 else bar.first_open

    def _when(self, at: int) -> datetime:
        bar = self.bars[at // 2]
        return bar.ts if at % 2 else bar.first_ts

    def _trip(self, span: Span, start: int, end: int) -> Trip | None:
        """The part of a span inside two moments."""
        a = max(span.start, start)
        marked = span.end is None or span.end > end
        b = end if marked else span.end
        if b <= a:
            return None
        return Trip(
            entry_day=a // 2,
            exit_day=b // 2,
            entry=self._price(a),
            exit=self._price(b),
            entered_at=self._when(a),
            exited_at=self._when(b),
            reason_in=span.reason_in,
            reason_out="still held at the end; valued at the last close"
            if marked
            else span.reason_out,
            marked=marked,
            days=(b - a + 1) // 2,
        )

    def score(self, spans: list[Span], where: Stretch) -> Scored:
        start, end = self._anchor(where), at_close(where.hi)
        trips = [t for s in spans if (t := self._trip(s, start, end)) is not None]
        return score(self.bars, where, trips, (where.lo, self._price(start)), self.request)

    def slice(self, where: Stretch) -> StudySlice:
        return self.score(self.plan.spans, where).slice

    def moves(self, step: int) -> tuple[list[Decimal], list[Decimal]]:
        """The price's moves while the rule was in and while it was out. ``step`` 2 is a whole
        day, from open to open or close to close; 1 tells the night from the day."""
        held, out = [], []
        last = at_close(len(self.bars) - 1)
        for a in range(self._anchor(Stretch("", self.plan.first, 0)), last - step + 1, step):
            move = self._price(a + step) / self._price(a) - 1
            (held if any(s.covers(a, a + step) for s in self.plan.spans) else out).append(move)
        return held, out


def _rule(kind: str, p: dict[str, Decimal]) -> str:
    if kind == "rsi2_reversion":
        return (
            f"Buy the next open when the {p['period']}-day RSI closes below {p['oversold']} and "
            f"the close is above its {p['average']}-day average. Sell at the next open after a "
            f"close above the {p['exit_average']}-day average."
        )
    if kind == "overnight_hold":
        return "Buy every close and sell the next open."
    if kind == "turn_of_month":
        return (
            "Buy the close of each month's last trading day and sell the close of trading day "
            f"{p['days_in']} of the next month."
        )
    return (
        f"At each month's end, hold for the next month if the close is above its "
        f"{p['average']}-day average, and be in cash if not. Trades fill at the next open."
    )


def _cautions(kind: str) -> list[str]:
    if kind == "rsi2_reversion":
        return [
            "This rule has been in print since about 2008, and the prices here begin in 2016. An "
            "edge everybody can read about tends to shrink, and this test cannot see it before "
            "that."
        ]
    if kind == "overnight_hold":
        return [
            "The night's gain is well known and looks good before costs. Collecting it takes two "
            "trades a day, about 500 a year, so read the figure after costs.",
            "It holds through every night and never during the day, so news that breaks after the "
            "close falls on it in full, with no chance to sell before the open.",
        ]
    if kind == "turn_of_month":
        return [
            "It trades twelve times a year, so ten years is about 120 tries for each symbol, all "
            "on the same days. That is little to judge from."
        ]
    return [
        "What this rule claims is smaller losses, not a higher return. Judge it by the largest "
        "drops first. It can only sell at a month's end, so a fast fall is taken in full.",
        "It changes its mind a handful of times in ten years, and one or two falls decide the "
        "whole result.",
    ]


def _kind_doubts(kind: str, study: DailyStudy, whole: StudySlice, mirror: StudySlice | None):
    out = []
    if mirror is not None:
        out.append(
            f"Before costs it made {whole.total_gross_return_pct}%, and after costs "
            f"{whole.total_return_pct}%. Its mirror, buying the open and selling the close, made "
            f"{mirror.total_gross_return_pct}% before and {mirror.total_return_pct}% after. Buy "
            f"and hold made {whole.benchmark_return_pct}%."
        )
        words = ("the nights", "the days")
    elif kind == "trend_200":
        words = ("the days it held", "the days it sat out")
        if whole.trades and whole.max_drawdown_pct >= whole.benchmark_max_drawdown_pct:
            out.append(
                "It did not do what it claims: its largest drop was no smaller than holding."
            )
    else:
        words = ("the days it held", "the days it sat out")
    if doubt := timing_doubt(*study.moves(1 if mirror is not None else 2), *words):
        out.append(doubt)
    return out


def _handling(kind: str, provider: str, holes: int) -> list[str]:
    at_the_close = kind in ("overnight_hold", "turn_of_month")
    out = [
        "One bar a day, the regular session"
        + (", from all US exchanges (the SIP feed)." if provider == "alpaca" else "."),
        "Prices are adjusted for splits, dividends and spin-offs, for the rule and for buy and "
        "hold alike. So an old price is not what a share sold for that day.",
        "It trades at the closing price without having seen it: which close to trade is known "
        "days before. A person would send an order for the close. Slippage is taken on it all "
        "the same."
        if at_the_close
        else "A decision is made after a close and fills at the next day's open.",
        "Each part and each year starts fresh. A holding that runs across the line is valued at "
        "the last close on one side and bought again, with its cost, on the other, so the parts "
        "can count more trades than the whole."
        if kind != "overnight_hold"
        else "Each part and each year starts fresh, at the close before its first day.",
        "Cash earns no interest.",
    ]
    if kind == "turn_of_month":
        out.append("Trading days are counted on the exchange's calendar, so a holiday is not one.")
    if kind == "overnight_hold":
        out.append(
            "The mirror buys and sells within one day. " + DAY_TRADE_NOTE.format(n="Every trade")
        )
    if holes:
        out.append(f"{_count(holes, 'trading day')} had no bar and could not be traded.")
    return out


def run_daily(
    request: BacktestRequest, params: dict[str, Decimal], history: History
) -> BacktestResult:
    kind = request.strategy
    info = catalog_entry(kind)
    bars = daily_bars(history.pages(request.symbol, "1Day", request.start, request.end))
    longest = max([int(v) for name, v in params.items() if name.endswith("average")] or [0])
    needed = max(longest, int(params.get("period", 0)) + 1, 1) + FEWEST_SCORED
    plan = RULES[kind](bars, params) if len(bars) >= needed else None
    if plan is None or len(bars) - plan.first < FEWEST_SCORED:
        whole_month = " and a month's end after them" if plan is not None else ""
        raise BacktestError(
            f"Only {_count(len(bars), 'trading day')} of bars for {request.symbol} between "
            f"{request.start} and {request.end}; {info.label} needs at least {needed}{whole_month}."
        )

    study = DailyStudy(bars, request, plan)
    whole = Stretch("Whole period", plan.first, len(bars) - 1)
    scored = study.score(plan.spans, whole)
    summary, sim = scored.slice, scored.sim
    metrics = metrics_of(sim.run, bars, whole, request)
    readings: list[StudySlice] = []
    if kind == "overnight_hold":
        readings = [
            study.slice(Stretch("Overnight: close to open", whole.lo, whole.hi)),
            study.score(
                daytime_hold(bars), Stretch("The mirror: open to close", whole.lo, whole.hi)
            ).slice,
        ]

    warnings: list[str] = [FAKE] if history.name == "fake" else []
    warnings += _kind_doubts(kind, study, summary, readings[1] if readings else None)
    if doubt := edge_doubt(summary):
        warnings.append(doubt)
    parts: list[Stretch] = []
    if request.out_of_sample_fraction > 0:
        parts = split(whole.lo, whole.hi, request.out_of_sample_fraction)
        if not parts:
            warnings.append(NO_HELD_OUT)
    in_sample, out_of_sample = [
        metrics_of(study.score(plan.spans, part).sim.run, bars, part, request) for part in parts
    ] or (None, None)
    warnings += standing_doubts(metrics, in_sample, out_of_sample, request)
    warnings += risk_lines(summary)
    cautions = _cautions(kind)
    warnings += cautions
    warnings.append(fill_note(request))
    if sim.run.open_at_end:
        warnings.append("The last holding was not sold. It is valued at the final close.")
    warnings += skipped_note(sim) + plan.notes
    if longest:
        warnings.append(warm_up_note(longest, bars[plan.first].day))
    warnings += data_doubts(bars, request) + left_out(history) + listed_note(sim.run.trades)

    begins = bars[plan.first - 1].ts if plan.from_close else bars[plan.first].first_ts
    holes = len(set(trading_days(bars[0].day, bars[-1].day)) - {b.day for b in bars})
    return BacktestResult(
        provider=history.name,
        strategy=kind,
        params=params,
        symbol=request.symbol,
        timeframe=request.timeframe,
        start=request.start,
        end=request.end,
        metrics=metrics,
        in_sample=in_sample,
        out_of_sample=out_of_sample,
        # The first point is the starting cash, before anything was bought.
        equity_curve=_thin([begins, *(b.ts for b in bars[plan.first :])], sim.run.equity),
        trades=sim.run.trades[-MAX_TRADES:],
        warnings=warnings,
        study=StudyReport(
            rule=_rule(kind, params),
            slippage_bps=request.slippage_bps,
            commission_per_order=request.commission_per_order,
            whole=summary,
            in_sample=study.slice(parts[0]) if parts else None,
            out_of_sample=study.slice(parts[1]) if parts else None,
            years=[study.slice(year) for year in by_year(bars, plan.first)],
            readings=readings,
            days=[DayCount(label=k, days=n) for k, n in plan.days.most_common()],
            handling=_handling(kind, history.name, holes),
            cautions=cautions,
            requests=history.requests,
        ),
    )
