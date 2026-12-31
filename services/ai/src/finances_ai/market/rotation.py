"""Momentum rotation (D-19): the first rule that holds many symbols at once.

It cannot be asked one symbol at a time, because which five to hold depends on all of the list. So
one request reads the whole list's daily bars, and one result comes back. It is kept under SPY, the
market it is shown beside. Its benchmark is not SPY but **the whole list held equally**, traded on
the same days at the same costs: that is the same shares without the choosing, so the difference
is what the choosing was worth.

**The choice.** At the last close of a month, each symbol's score is its close a month ago over its
close ``lookback`` months ago. The latest month is left out, as the published rule does, because
last month's winners tend to give some back. The best ``top`` are bought at the next open. A tie
goes to the earlier in the alphabet, which knows nothing about how either did.

**What cannot be known.** The choice reads nothing after that close. When a chosen symbol then does
not trade at the next open, its share stays in cash for the month: buying the sixth best instead
would be using a fact from the next morning. One that is to be sold and does not trade is sold at
its next open.

Every side is whole shares, pays slippage and commission on every trade, and is brought back to
equal parts once a month.
"""

from __future__ import annotations

from collections import Counter
from dataclasses import dataclass, field
from datetime import datetime
from decimal import ROUND_HALF_UP, Decimal

from finances_ai.market.backtest import (
    PCT,
    PRICE,
    BacktestError,
    _count,
    _fill_price,
    _Run,
    _thin,
    largest_drop,
    pct,
    standing_doubts,
)
from finances_ai.market.daily_studies import DailyBar, daily_bars
from finances_ai.market.history import History, left_out
from finances_ai.market.provider import MarketDataError
from finances_ai.market.strategies import catalog_entry
from finances_ai.market.study_money import (
    FAKE,
    MAX_TRADES,
    NO_HELD_OUT,
    Stretch,
    by_year,
    costless,
    edge_doubt,
    fill_note,
    hold_curve,
    lead_could_be_chance,
    listed_note,
    mean,
    metrics_of,
    percent,
    risk_lines,
    said_date,
    split,
)
from finances_ai.market.universe import UNIVERSE
from finances_ai.models import BacktestRequest, BacktestResult, BacktestTrade
from finances_ai.study_models import (
    DayCount,
    MonthPicks,
    PortfolioReport,
    StudyReport,
    StudySlice,
    StudyUniverse,
)

MARKET = "SPY"
# A month's last price may be this many trading days old. Older, and it is not that month's price.
STALE_DAYS = 5
# Less than this invested on an average day, and whole shares are shaping the result.
WELL_INVESTED = Decimal(95)


@dataclass
class Prices:
    """Every symbol on SPY's trading days. ``known`` is the last close so far, for valuing."""

    days: list[DailyBar]
    opens: dict[str, list[Decimal | None]]
    closes: dict[str, list[Decimal | None]]
    known: dict[str, list[Decimal | None]]

    @classmethod
    def of(cls, bars: dict[str, list[DailyBar]]) -> Prices:
        days = bars[MARKET]
        opens, closes, known = {}, {}, {}
        for symbol, rows in bars.items():
            by_day = {b.day: b for b in rows}
            found = [by_day.get(d.day) for d in days]
            opens[symbol] = [b.first_open if b else None for b in found]
            closes[symbol] = [b.last if b else None for b in found]
            last, so_far = None, []
            for close in closes[symbol]:
                last = close if close is not None else last
                so_far.append(last)
            known[symbol] = so_far
        return cls(days, opens, closes, known)

    def close_by(self, symbol: str, i: int) -> Decimal | None:
        """The close on a day, or the newest one in the few days before it."""
        closes = self.closes[symbol]
        for j in range(i, max(-1, i - STALE_DAYS), -1):
            if closes[j] is not None:
                return closes[j]
        return None


@dataclass
class Choices:
    """What each side holds from each day's open. The keys are the days the trades fill."""

    best: dict[int, list[str]] = field(default_factory=dict)
    everything: dict[int, list[str]] = field(default_factory=dict)


def month_ends(days: list[DailyBar]) -> list[int]:
    """The last day of each month that a later day proves is over."""
    return [i for i in range(len(days) - 1) if days[i].day.month != days[i + 1].day.month]


def rank(prices: Prices, now: int, recent: int, old: int) -> list[str]:
    """Best first, by the close at ``recent`` over the close at ``old``. ``now`` is the day of the
    choice: a symbol with no price around it is not trading and cannot be chosen."""
    scores = {}
    for symbol in prices.opens:
        before, after = prices.close_by(symbol, old), prices.close_by(symbol, recent)
        if before is not None and after is not None and prices.close_by(symbol, now) is not None:
            scores[symbol] = after / before - 1
    return sorted(scores, key=lambda s: (-scores[s], s))


def choose(prices: Prices, top: int, lookback: int) -> Choices:
    ends = month_ends(prices.days)
    out = Choices()
    for k in range(lookback, len(ends)):
        ranked = rank(prices, ends[k], ends[k - 1], ends[k - lookback])
        if ranked:
            out.best[ends[k] + 1] = ranked[:top]
            out.everything[ends[k] + 1] = ranked
    return out


# --- holding many at once ------------------------------------------------------------------------


@dataclass
class _Lot:
    """One symbol from the day it was bought until the day none is left."""

    entered_at: datetime
    reason: str
    entry_day: int
    held: int = 0
    bought: int = 0
    printed_in: Decimal = Decimal(0)
    paid: Decimal = Decimal(0)
    sold: int = 0
    printed_out: Decimal = Decimal(0)
    received: Decimal = Decimal(0)
    commissions: Decimal = Decimal(0)


@dataclass
class Book:
    equity: list[Decimal]
    trades: list[BacktestTrade] = field(default_factory=list)
    gross: list[Decimal] = field(default_factory=list)
    net: list[Decimal] = field(default_factory=list)
    days_in: int = 0
    # The share of the money in shares, day by day.
    invested: list[Decimal] = field(default_factory=list)
    # The same for the symbol that stands in for cash. All zero when none was named.
    aside: list[Decimal] = field(default_factory=list)
    not_traded: int = 0
    too_small: int = 0


def hold(
    prices: Prices,
    where: Stretch,
    targets: dict[int, list[str]],
    slots: int | None,
    request: BacktestRequest,
    parts: dict[int, dict[str, Decimal]] | None = None,
    like_cash: str | None = None,
) -> Book:
    """Equal parts of whatever ``targets`` says, from each of its days' open.

    ``slots`` is how many parts the money is cut into; None is one for each target. ``parts`` gives
    each target a share of the money of its own instead. ``like_cash`` is a symbol that stands in
    for cash, so a day with nothing else held is not a day in. A stretch starts fresh with the
    newest targets there are, bought at its first open.
    """
    bps, commission = request.slippage_bps, request.commission_per_order
    cash = request.initial_cash
    book = Book([cash])
    lots: dict[str, _Lot] = {}
    leaving: set[str] = set()

    def sell(symbol: str, shares: int, i: int, printed: Decimal, why: str) -> None:
        nonlocal cash
        lot = lots[symbol]
        proceeds = shares * _fill_price(printed, "sell", bps)
        cash += proceeds - commission
        lot.held -= shares
        lot.sold += shares
        lot.printed_out += shares * printed
        lot.received += proceeds
        lot.commissions += commission
        if lot.held == 0:
            _close(book, symbol, lots.pop(symbol), i, prices.days[i].first_ts, why)

    def buy(symbol: str, shares: int, i: int, printed: Decimal, why: str) -> None:
        nonlocal cash
        cost = shares * _fill_price(printed, "buy", bps)
        cash -= cost + commission
        lot = lots.setdefault(symbol, _Lot(prices.days[i].first_ts, why, i))
        lot.held += shares
        lot.bought += shares
        lot.printed_in += shares * printed
        lot.paid += cost
        lot.commissions += commission

    start = max((d for d in targets if d <= where.lo), default=None)
    for i in range(where.lo, where.hi + 1):
        chosen_on = i if i in targets or i != where.lo else start
        wanted = targets.get(chosen_on)
        if wanted is not None:
            leaving = set(lots) - set(wanted)
        for symbol in sorted(leaving):
            printed = prices.opens[symbol][i]
            if printed is not None:
                sell(symbol, lots[symbol].held, i, printed, "no longer chosen")
                leaving.discard(symbol)
        if wanted:
            worth = cash + sum(
                lot.held * (prices.opens[s][i] or prices.known[s][i - 1]) for s, lot in lots.items()
            )
            equal = worth / (slots or len(wanted))
            shares_of = parts[chosen_on] if parts is not None else None
            buys = []
            for place, symbol in enumerate(wanted, start=1):
                printed = prices.opens[symbol][i]
                if printed is None:
                    book.not_traded += 1
                    continue
                price = _fill_price(printed, "buy", bps)
                part = equal if shares_of is None else worth * shares_of[symbol]
                aim = max(0, int((part - commission) / price))
                have = lots[symbol].held if symbol in lots else 0
                if aim == 0:
                    book.too_small += 1
                if aim < have:
                    sell(symbol, have - aim, i, printed, "its part was too small for one share")
                elif aim > have:
                    why = (
                        f"ranked {place}"
                        if shares_of is None
                        else f"{pct(shares_of[symbol])}% of the money"
                    )
                    buys.append((symbol, aim - have, printed, price, why))
            # Every sale first, because the buys are paid for with them.
            for symbol, shares, printed, price, why in buys:
                shares = min(shares, int((cash - commission) / price))
                if shares > 0:
                    buy(symbol, shares, i, printed, why)
        in_shares = sum((lot.held * prices.known[s][i] for s, lot in lots.items()), Decimal(0))
        book.equity.append(cash + in_shares)
        book.invested.append(in_shares / book.equity[-1])
        aside = lots.get(like_cash)
        book.aside.append(
            aside.held * prices.known[like_cash][i] / book.equity[-1] if aside else Decimal(0)
        )
        book.days_in += any(symbol != like_cash for symbol in lots)

    for symbol, lot in sorted(lots.items()):
        # Not sold: valued at the last close, as every other side is.
        last = prices.known[symbol][where.hi]
        lot.sold += lot.held
        lot.printed_out += lot.held * last
        lot.received += lot.held * last
        _close(
            book, symbol, lot, None, prices.days[where.hi].ts,
            "still held at the end; valued at the last close",
        )  # fmt: skip
    return book


def _close(book: Book, symbol: str, lot: _Lot, day: int | None, at: datetime, why: str) -> None:
    """A holding from start to finish as one trade, at its average prices in and out."""
    pnl = lot.received - lot.paid - lot.commissions
    book.gross.append(lot.printed_out / lot.printed_in - 1)
    book.net.append(pnl / lot.paid)
    book.trades.append(
        BacktestTrade(
            entered_at=lot.entered_at,
            exited_at=at,
            quantity=lot.bought,
            entry_price=(lot.paid / lot.bought).quantize(PRICE, ROUND_HALF_UP),
            exit_price=(lot.received / lot.sold).quantize(PRICE, ROUND_HALF_UP),
            pnl=pnl.quantize(PCT, ROUND_HALF_UP),
            return_pct=pct(pnl / lot.paid),
            reason_in=f"{symbol}: {lot.reason}",
            reason_out=why,
            same_day=day is not None and day == lot.entry_day,
        )
    )


# --- the study -----------------------------------------------------------------------------------


class Rotation:
    def __init__(
        self, prices: Prices, choices: Choices, top: int, request: BacktestRequest
    ) -> None:
        self.prices = prices
        self.choices = choices
        self.top = top
        self.request = request

    def rule(self, where: Stretch, request: BacktestRequest | None = None) -> Book:
        return hold(self.prices, where, self.choices.best, self.top, request or self.request)

    def everything(self, where: Stretch) -> Book:
        return hold(self.prices, where, self.choices.everything, None, self.request)

    def market(self, where: Stretch) -> list[Decimal]:
        first = self.prices.days[where.lo].first_open
        return hold_curve(self.prices.days, where, (where.lo, first), self.request)

    def slice(self, where: Stretch, book: Book | None = None) -> StudySlice:
        start = self.request.initial_cash
        book = book or self.rule(where)
        whole_list, market = self.everything(where).equity, self.market(where)
        free = self.rule(where, costless(self.request)).equity
        gross, net = mean(book.gross), mean(book.net)
        return StudySlice(
            label=where.label,
            days=where.count,
            trades=len(book.trades),
            avg_gross_pct=percent(gross),
            avg_cost_pct=None if gross is None or net is None else percent(gross - net),
            avg_net_pct=percent(net),
            win_rate_pct=pct(Decimal(sum(n > 0 for n in book.net)) / len(book.net))
            if book.net
            else None,
            total_return_pct=pct(book.equity[-1] / start - 1),
            benchmark_return_pct=pct(whole_list[-1] / start - 1),
            total_gross_return_pct=pct(free[-1] / start - 1),
            exposure_pct=pct(Decimal(book.days_in) / where.count),
            max_drawdown_pct=pct(largest_drop(book.equity)),
            benchmark_max_drawdown_pct=pct(largest_drop(whole_list)),
            spy_return_pct=pct(market[-1] / start - 1),
            spy_max_drawdown_pct=pct(largest_drop(market)),
        )

    def metrics(self, where: Stretch, book: Book):
        benchmark = self.everything(where).equity[-1] / self.request.initial_cash - 1
        run = _Run(book.equity, book.trades, book.days_in, benchmark, open_at_end=True)
        return metrics_of(run, self.prices.days, where, self.request)


def survivorship(universe: StudyUniverse) -> str:
    if universe.by_rule:
        return universe.caution
    return (
        f"The {len(universe.symbols)} names were written down in {universe.chosen_on.year} from "
        "what trades most today. Names that were big at the start and fell out of the top are "
        "missing, so this rule could never buy one and lose on it. That flatters it. Holding the "
        "whole list is flattered too, so compare the rule with that, and do not read either "
        "return as what a person choosing back then would have made."
    )


def _cautions(top: int) -> list[str]:
    return [
        f"Stocks rise and fall together, and {top} held at once are often {top} of one kind. This "
        "is one portfolio over one stretch of history, not many separate tries.",
        "Do not pick a symbol, a month or a number to hold because it did well here.",
        "This rule was published in the 1990s, long before these prices begin.",
    ]


def _chance(choices: Choices, rule: Book, everything: Book, lo: int) -> list[str]:
    """Month against month: did choosing lead holding all of it by more than luck would?"""
    # Equity has one point before the first day, so a day's close is one place along.
    marks = [0, *(d - lo for d in sorted(choices.best) if d > lo), len(rule.equity) - 1]
    leads = [
        rule.equity[b] / rule.equity[a] - everything.equity[b] / everything.equity[a]
        for a, b in zip(marks, marks[1:], strict=False)
    ]
    average = mean(leads)
    if average is None:
        return []
    if average <= 0:
        return [
            f"The choosing adds nothing: the average month was {percent(average)}% against holding "
            "all of the list equally."
        ]
    if lead_could_be_chance(leads):
        return [
            f"The average month led holding all of the list by {percent(average)}%, but by little "
            f"enough over {_count(len(leads), 'month')} that it could be chance."
        ]
    return []


def _read(
    symbols: list[str], request: BacktestRequest, history: History
) -> dict[str, list[DailyBar]]:
    out = {}
    for symbol in symbols:
        try:
            out[symbol] = daily_bars(history.pages(symbol, "1Day", request.start, request.end))
        except MarketDataError as exc:
            raise MarketDataError(
                f"{symbol}, {len(out) + 1} of {len(symbols)}: {exc}. This rule needs all of them"
            ) from exc
    return out


def _part_notes(book: Book, everything: Book, prices: Prices, choices: Choices) -> list[str]:
    out = []
    never = sorted(s for s, closes in prices.known.items() if closes[-1] is None)
    if never:
        out.append(f"There were no prices at all for {', '.join(never)}.")
    first = set(choices.everything[min(choices.everything)])
    late = sorted(set().union(*choices.everything.values()) - first)
    if late:
        out.append(
            f"{', '.join(late)} had too little history at first and could be chosen only later."
        )
    if book.not_traded:
        out.append(
            f"A chosen symbol did not trade on the morning it was to be bought or evened up, "
            f"{_count(book.not_traded, 'time')}. If it was not held yet, its part stayed in cash."
        )
    for name, side in (("The rule", book), ("Holding all of them", everything)):
        share = pct(mean(side.invested) or Decimal(0))
        if share < WELL_INVESTED:
            out.append(
                f"{name} had {share}% of its money in shares on an average day. Whole shares do "
                "not divide evenly, so more starting cash would leave less of it idle."
            )
    return out


def _handling(provider: str, members: str, lookback: int, first: str) -> list[str]:
    return [
        f"One bar a day for each of the {members}"
        + (", from all US exchanges (the SIP feed)." if provider == "alpaca" else "."),
        "Prices are adjusted for splits, dividends and spin-offs, on every side alike.",
        f"The choice is made after a month's last close and fills at the next open. The first is "
        f"on {first}, once there are {lookback} months to look back on.",
        "Every month each holding is brought back to an equal part, for the rule and for holding "
        "the whole list alike, and every one of those trades pays its costs.",
        "The whole list means every symbol the rule could have chosen that month.",
        "A tie goes to the earlier in the alphabet. A chosen symbol that does not trade at the "
        "open leaves its part in cash, and one to be sold waits for its next open.",
        "A trade here is one symbol from the day it was chosen until the day it was dropped, at "
        "its average prices in and out.",
        "The list includes a few funds that hold bonds, gold or foreign stocks, so the rule can "
        "leave US stocks without going to cash.",
        "Each part and each year starts fresh with the newest choice, bought at its first open.",
    ]


def run_rotation(
    request: BacktestRequest,
    params: dict[str, Decimal],
    history: History,
    universe: StudyUniverse = UNIVERSE,
) -> BacktestResult:
    info = catalog_entry(request.strategy)
    if request.symbol != MARKET:
        raise BacktestError(
            f"{info.label} holds many symbols of the fixed list at once, so it is not run on "
            f"{request.symbol}. It is kept under {MARKET}, the market it is shown beside."
        )
    top, lookback = int(params["top"]), int(params["lookback"])
    size = len(universe.symbols)
    # "21 funds", or only the number for the default list.
    count = f"{size} {universe.holds}" if universe.holds else str(size)
    if size < 2 * top:
        raise BacktestError(
            f"Holding {top} of {count} is not a choice, because it is more than half of them. "
            f"Hold at most {size // 2}."
        )
    bars = _read(universe.symbols, request, history)
    prices = Prices.of(bars)
    choices = choose(prices, top, lookback)
    if not choices.best:
        raise BacktestError(
            f"Only {_count(len(month_ends(prices.days)), 'finished month')} of {MARKET} prices "
            f"between {request.start} and {request.end}; {info.label} needs at least "
            f"{lookback + 1}, and a day after them."
        )

    first, last = min(choices.best), len(prices.days) - 1
    whole = Stretch("Whole period", first, last)
    study = Rotation(prices, choices, top, request)
    book, everything = study.rule(whole), study.everything(whole)
    summary = study.slice(whole, book)
    metrics = study.metrics(whole, book)
    equally = f"holding all {count} equally"

    warnings: list[str] = [FAKE] if history.name == "fake" else []
    warnings.append(survivorship(universe))
    warnings += _chance(choices, book, everything, first)
    if doubt := edge_doubt(summary):
        warnings.append(doubt)
    parts: list[Stretch] = []
    if request.out_of_sample_fraction > 0:
        parts = split(first, last, request.out_of_sample_fraction)
        if not parts:
            warnings.append(NO_HELD_OUT)
    in_sample, out_of_sample = [study.metrics(p, study.rule(p)) for p in parts] or (None, None)
    warnings += standing_doubts(
        metrics, in_sample, out_of_sample, request, against=equally[0].upper() + equally[1:]
    )
    warnings.append(
        f"Holding {MARKET} alone returned {summary.spy_return_pct}% over the same days, with a "
        f"largest drop of {summary.spy_max_drawdown_pct}%."
    )
    warnings += risk_lines(summary, equally)
    cautions = _cautions(top)
    warnings += cautions
    warnings.append(fill_note(request))
    warnings += _part_notes(book, everything, prices, choices)
    begun = prices.days[0].day
    if (begun - request.start).days > 10:
        warnings.append(f"Prices begin on {said_date(begun)}. Nothing before that was tested.")
    if (request.end - prices.days[-1].day).days > 10:
        ended = said_date(prices.days[-1].day)
        warnings.append(f"Prices end on {ended}. Nothing after that was tested.")
    warnings += left_out(history) + listed_note(book.trades)

    chosen = Counter({"Traded at the open, back to equal parts": 0, "Held what it had": 0})
    for i in range(first, last + 1):
        chosen[
            "Traded at the open, back to equal parts" if i in choices.best else "Held what it had"
        ] += 1
    days = prices.days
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
            rule=(
                f"At each month's end, rank all {count} by their return over the last {lookback} "
                f"months without the latest one, and hold the top {top} equally for the next month."
            ),
            slippage_bps=request.slippage_bps,
            commission_per_order=request.commission_per_order,
            whole=summary,
            in_sample=study.slice(parts[0]) if parts else None,
            out_of_sample=study.slice(parts[1]) if parts else None,
            years=[study.slice(year) for year in by_year(days, first)],
            days=[DayCount(label=k, days=n) for k, n in chosen.most_common()],
            handling=_handling(
                history.name,
                f"{size} {universe.holds or 'symbols'}",
                lookback,
                said_date(days[first].day),
            ),
            # The first is said before anything else, here and wherever the study is summed up.
            cautions=[survivorship(universe), *cautions],
            portfolio=PortfolioReport(
                size=size,
                top=top,
                holds=universe.holds,
                picks=[
                    MonthPicks(bought_on=days[i].day, symbols=names)
                    for i, names in sorted(choices.best.items())
                ],
            ),
            requests=history.requests,
        ),
    )
