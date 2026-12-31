"""Rules that share the money out among a few funds of their own, once a month (D-19).

Both decide at the last close of a month, from closes up to that one, and trade at the next open.
Money they keep out of the market goes into BIL, a fund of Treasury bills, and not into cash that
earns nothing. The buying and selling is ``rotation.hold``, so whole shares, slippage and
commission are treated as they are for the rotation.

**volatility_managed**, after Moreira and Muir, "Volatility-Managed Portfolios" (Journal of Finance,
2017). The part in SPY is the target over how much SPY swung, and never more than all of it. This is
a plainer version: theirs scales by the variance and may borrow. Its benchmark is SPY alone.

**trend_allocation**, after Faber, "A Quantitative Approach to Tactical Asset Allocation" (Journal
of Wealth Management, 2007). Its benchmark is the same five funds held equally, evened up on the
same days, and SPY alone is said beside it.

**The funds** are fixed here and are part of the rule. A fund with no prices from the start is
refused: a rule that quietly ran without one of its five would be another rule.
"""

from __future__ import annotations

from collections import Counter
from collections.abc import Callable, Sequence
from dataclasses import dataclass
from decimal import Decimal
from statistics import stdev

from finances_ai.market.backtest import (
    FEW_TRADES,
    BacktestError,
    _count,
    _thin,
    pct,
    standing_doubts,
)
from finances_ai.market.history import History, left_out
from finances_ai.market.rotation import (
    MARKET,
    STALE_DAYS,
    WELL_INVESTED,
    Book,
    Choices,
    Prices,
    Rotation,
    _chance,
    _read,
    hold,
    month_ends,
)
from finances_ai.market.strategies import catalog_entry
from finances_ai.market.study_money import (
    FAKE,
    MAX_TRADES,
    NO_HELD_OUT,
    Stretch,
    by_year,
    fill_note,
    listed_note,
    mean,
    said_date,
    split,
)
from finances_ai.models import BacktestRequest, BacktestResult
from finances_ai.study_models import (
    DayCount,
    MonthPicks,
    PortfolioReport,
    StudyReport,
    StudySlice,
)

BILLS = "BIL"
SESSIONS_A_YEAR = 252
SLEEVES = ("SPY", "EFA", "IEF", "VNQ", "DBC")
FIFTH = Decimal(1) / len(SLEEVES)

# Each month's shares of the money, by the day they are traded on.
Parts = dict[int, dict[str, Decimal]]


def yearly_swing(moves: Sequence[Decimal]) -> Decimal:
    """The standard deviation of daily moves (over n - 1), put over a year."""
    return stdev(moves) * Decimal(SESSIONS_A_YEAR).sqrt()


def _moves(values: Sequence[Decimal]) -> list[Decimal]:
    return [b / a - 1 for a, b in zip(values, values[1:], strict=False)]


# --- the rules -----------------------------------------------------------------------------------


def volatility_parts(prices: Prices, params: dict[str, Decimal]) -> Parts:
    window, target = int(params["window"]), params["target"] / 100
    # Its days are SPY's own, so there is a close on every one.
    closes = prices.known[MARKET]
    out: Parts = {}
    for end in month_ends(prices.days):
        if end < window:
            continue
        swing = yearly_swing(_moves(closes[end - window : end + 1]))
        share = Decimal(1) if swing <= target else target / swing
        out[end + 1] = {MARKET: share}
        if share < 1:
            out[end + 1][BILLS] = 1 - share
    return out


def trend_parts(prices: Prices, params: dict[str, Decimal]) -> Parts:
    months = int(params["months"])
    ends = month_ends(prices.days)
    out: Parts = {}
    for k in range(months - 1, len(ends)):
        held = {}
        for symbol in SLEEVES:
            closes = [prices.close_by(symbol, end) for end in ends[k - months + 1 : k + 1]]
            # A month with no price leaves no average, and what cannot be judged is not held.
            if None not in closes and closes[-1] > sum(closes) / months:
                held[symbol] = FIFTH
        if len(held) < len(SLEEVES):
            held[BILLS] = FIFTH * (len(SLEEVES) - len(held))
        out[ends[k] + 1] = held
    return out


@dataclass(frozen=True)
class Kind:
    parts: Callable[[Prices, dict[str, Decimal]], Parts]
    held: str
    # What it is compared with, after the word "holding".
    against: str
    # The same for the report, where None is all of its funds, equally.
    said_against: str | None
    # How many funds it is compared with, and what to call them.
    size: int
    holds: str | None
    # The prices it needs before its first choice, in words.
    needs: Callable[[dict[str, Decimal]], str]


KINDS = {
    "volatility_managed": Kind(
        volatility_parts,
        "SPY and BIL",
        "SPY alone",
        "SPY alone",
        1,
        None,
        lambda p: f"{p['window']} sessions before a month's end, and a day after it",
    ),
    "trend_allocation": Kind(
        trend_parts,
        "SPY, EFA, IEF, VNQ, DBC and BIL",
        "all 5 funds equally",
        None,
        len(SLEEVES),
        "funds",
        lambda p: f"{p['months']} finished months, and a day after them",
    ),
}


# --- the study -----------------------------------------------------------------------------------


class Allocation(Rotation):
    """The rotation's scoring, with shares of the money that are not equal."""

    def __init__(self, kind: str, prices: Prices, parts: Parts, request: BacktestRequest) -> None:
        self.kind = kind
        self.parts = parts
        targets = {i: list(shares) for i, shares in parts.items()}
        super().__init__(
            prices, Choices(targets, {i: list(SLEEVES) for i in parts}), len(SLEEVES), request
        )

    def rule(self, where: Stretch, request: BacktestRequest | None = None) -> Book:
        return hold(
            self.prices,
            where,
            self.choices.best,
            None,
            request or self.request,
            parts=self.parts,
            like_cash=BILLS,
        )

    def everything(self, where: Stretch) -> Book:
        if self.kind == "volatility_managed":
            return Book(self.market(where))
        return super().everything(where)

    def slice(self, where: Stretch, book: Book | None = None) -> StudySlice:
        out = super().slice(where, book)
        if self.kind != "volatility_managed":
            return out
        # Its benchmark is SPY already, and the same figure twice looks like two.
        return out.model_copy(update={"spy_return_pct": None, "spy_max_drawdown_pct": None})


def _check_funds(prices: Prices, funds: list[str], label: str) -> None:
    for symbol in funds:
        first = next((i for i, c in enumerate(prices.closes[symbol]) if c is not None), None)
        if first is None:
            raise BacktestError(
                f"There are no prices for {symbol} in this period, and {label} needs all of its "
                f"funds: {', '.join(funds)}."
            )
        if first > STALE_DAYS:
            raise BacktestError(
                f"Prices for {symbol} begin on {said_date(prices.days[first].day)}, after the "
                f"others. {label} needs all of its funds from the start, so begin it then or later."
            )


def _rule(kind: str, p: dict[str, Decimal]) -> str:
    if kind == "volatility_managed":
        return (
            f"At each month's end, measure how much SPY swung over the last {p['window']} "
            f"sessions, put over a year. Hold {p['target']}% divided by that in SPY for the next "
            "month, never more than all of the money, and the rest in BIL."
        )
    return (
        "A fifth of the money for each of SPY, EFA, IEF, VNQ and DBC. At each month's end, hold a "
        f"fund for the next month if it closed above the average of its last {p['months']} "
        "month-end closes. If not, its fifth goes into BIL."
    )


def _cautions(kind: str, p: dict[str, Decimal]) -> list[str]:
    if kind == "volatility_managed":
        return [
            "This rule cannot return more than holding in a rising market, by design: it never "
            "holds more than all of SPY, and often holds less. What to look at is the largest drop "
            "and how bumpy the ride was.",
            "This rule was published in 2017, by Moreira and Muir, and most of the prices here are "
            "from after that. Theirs may also borrow to hold more than all of it in calm months, "
            "and this one never does.",
            "It is disputed. Cederburg, O'Doherty, Wang and Yan went over it in 2020 and found "
            "that it did not reliably do better for somebody who had to choose without knowing "
            "what came next.",
            f"It looks once a month, so a fast fall is taken with whatever it held. {p['target']}% "
            f"and {p['window']} sessions are one choice of settings. Trying others and keeping the "
            "best is that many tries.",
        ]
    return [
        "The five funds stand for the five markets in the 2007 paper: US shares, shares abroad, "
        "Treasuries, real estate and commodities. The youngest of them began in 2006 and BIL in "
        "2007, years before these prices begin in 2016, so the list has little hindsight in it. "
        "It is not none: the paper is remembered because the idea had worked.",
        "This is one stretch of history with no long bear market in it, and a long one is what "
        "this rule is for. In 2022 bonds fell together with stocks, so spreading the money helped "
        "less than usual that year.",
        "This rule was published in 2007, by Faber, years before these prices begin.",
        "Trying 8, 10 and 12 months and keeping the best is three tries, not one.",
    ]


def _ride(whole: StudySlice, book: Book, other: Book, against: str) -> list[str]:
    """What the two returns leave out, and what both of these rules are for."""
    out = [
        f"The largest drop from a high was {whole.max_drawdown_pct}%, against "
        f"{whole.benchmark_max_drawdown_pct}% for holding {against}, measured at each day's close.",
        "How bumpy the ride was: day to day, its value swung by "
        f"{pct(yearly_swing(_moves(book.equity)))}% put over a year, against "
        f"{pct(yearly_swing(_moves(other.equity)))}% for holding {against}. Lower is smoother.",
        f"On an average day {pct(mean(book.aside) or Decimal(0))}% of its money was in {BILLS}, "
        "a fund of Treasury bills, which hardly moves and pays interest.",
    ]
    if whole.max_drawdown_pct >= whole.benchmark_max_drawdown_pct:
        out.insert(
            1,
            "So it did not do what it is for: its largest drop was no smaller than holding "
            f"{against}.",
        )
    return out


def _handling(kind: str, provider: str, funds: list[str], first: str) -> list[str]:
    return [
        f"One bar a day for each of {', '.join(funds)}"
        + (", from all US exchanges (the SIP feed)." if provider == "alpaca" else "."),
        "Prices are adjusted for splits, dividends and spin-offs, on every side alike. So what "
        f"{BILLS} pays is counted.",
        f"The choice is made after a month's last close and fills at the next open. The first is "
        f"on {first}.",
        "Holding SPY alone is one buy on the first day, with the same costs."
        if kind == "volatility_managed"
        else "Holding all five equally is brought back to equal parts on the same days, and pays "
        "the same costs.",
        "A fund that does not trade at the open leaves its part in cash, and one to be sold waits "
        "for its next open.",
        "A trade here is one fund from the day it was bought until the day none of it was left, "
        "at its average prices in and out. A month that only made its part larger or smaller is "
        "not a trade of its own, but its costs are paid.",
        '"Days in" is the days it held anything but ' + BILLS + ".",
        "Each part and each year starts fresh with the newest choice, bought at its first open.",
    ]


def run_allocation(
    request: BacktestRequest, params: dict[str, Decimal], history: History
) -> BacktestResult:
    info = catalog_entry(request.strategy)
    kind = KINDS[request.strategy]
    if request.symbol != MARKET:
        raise BacktestError(
            f"{info.label} trades its own funds, {', '.join(info.funds)}, so it is not run on "
            f"{request.symbol}. It is kept under {MARKET}."
        )
    bars = _read(info.funds, request, history)
    prices = Prices.of(bars)
    if prices.days:
        _check_funds(prices, info.funds, info.label)
    parts = kind.parts(prices, params)
    if not parts:
        raise BacktestError(
            f"Only {_count(len(prices.days), 'trading day')} of {MARKET} prices between "
            f"{request.start} and {request.end}; {info.label} needs {kind.needs(params)}."
        )

    days = prices.days
    first, last = min(parts), len(days) - 1
    whole = Stretch("Whole period", first, last)
    study = Allocation(request.strategy, prices, parts, request)
    book, other = study.rule(whole), study.everything(whole)
    summary = study.slice(whole, book)
    metrics = study.metrics(whole, book)
    ride = _ride(summary, book, other, kind.against)
    cautions = _cautions(request.strategy, params)

    held_out: list[Stretch] = []
    if request.out_of_sample_fraction > 0:
        held_out = split(first, last, request.out_of_sample_fraction)
    in_sample, out_of_sample = [study.metrics(p, study.rule(p)) for p in held_out] or (None, None)
    doubts = standing_doubts(
        metrics, in_sample, out_of_sample, request, against=f"Holding {kind.against}"
    )

    warnings: list[str] = [FAKE] if history.name == "fake" else []
    warnings.append(cautions[0])
    if request.strategy == "volatility_managed":
        warnings += ride + doubts
    else:
        warnings += _chance(study.choices, book, other, first) + doubts
        warnings.append(
            f"Holding {MARKET} alone returned {summary.spy_return_pct}% over the same days, with a "
            f"largest drop of {summary.spy_max_drawdown_pct}%."
        )
        warnings += ride
    if metrics.trades < FEW_TRADES:
        warnings.append(
            f"The few trades are how they are counted: one ends only when none of a fund is left. "
            f"It set its parts anew {_count(len(parts), 'time')}."
        )
    if request.out_of_sample_fraction > 0 and not held_out:
        warnings.append(NO_HELD_OUT)
    warnings += cautions[1:]
    warnings.append(fill_note(request))
    if book.not_traded:
        warnings.append(
            "A fund did not trade on the morning it was to be bought or evened up, "
            f"{_count(book.not_traded, 'time')}. If it was not held yet, its part stayed in cash."
        )
    if (share := pct(mean(book.invested) or Decimal(0))) < WELL_INVESTED:
        warnings.append(
            f"The rule had {share}% of its money in funds on an average day. Whole shares do not "
            "divide evenly, so more starting cash would leave less of it idle."
        )
    if (days[0].day - request.start).days > 10:
        warnings.append(
            f"Prices begin on {said_date(days[0].day)}. Nothing before that was tested."
        )
    if (request.end - days[-1].day).days > 10:
        warnings.append(f"Prices end on {said_date(days[-1].day)}. Nothing after that was tested.")
    warnings += left_out(history) + listed_note(book.trades)

    traded = "Traded at the open, back to its parts"
    chosen = Counter(traded if i in parts else "Held what it had" for i in range(first, last + 1))
    return BacktestResult(
        provider=history.name,
        strategy=request.strategy,
        params=params,
        symbol=request.symbol,
        timeframe=request.timeframe,
        start=request.start,
        end=request.end,
        metrics=metrics.model_copy(update={"bars": sum(len(b) for b in bars.values())}),
        in_sample=in_sample,
        out_of_sample=out_of_sample,
        equity_curve=_thin([days[first].first_ts, *(d.ts for d in days[first:])], book.equity),
        trades=book.trades[-MAX_TRADES:],
        warnings=warnings,
        study=StudyReport(
            rule=_rule(request.strategy, params),
            slippage_bps=request.slippage_bps,
            commission_per_order=request.commission_per_order,
            whole=summary,
            in_sample=study.slice(held_out[0]) if held_out else None,
            out_of_sample=study.slice(held_out[1]) if held_out else None,
            years=[study.slice(year) for year in by_year(days, first)],
            days=[DayCount(label=k, days=n) for k, n in chosen.most_common()],
            handling=_handling(
                request.strategy, history.name, info.funds, said_date(days[first].day)
            ),
            cautions=cautions,
            portfolio=PortfolioReport(
                size=kind.size,
                top=kind.size,
                holds=kind.holds,
                held=kind.held,
                against=kind.said_against,
                picks=[
                    MonthPicks(
                        bought_on=days[i].day,
                        symbols=list(shares),
                        parts=[pct(share) for share in shares.values()],
                    )
                    for i, shares in sorted(parts.items())
                ],
            ),
            requests=history.requests,
        ),
    )
