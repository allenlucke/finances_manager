"""Momentum rotation (D-19), on a made-up list of a few symbols worked out by hand.

Prices are flat within a month unless a day is named. With a look-back of two months, the choice at
March's end is February's close over January's, and April 1 is the first day held.
"""

from datetime import UTC, date, datetime
from decimal import Decimal

import httpx
import pytest

from finances_ai.market import AlpacaProvider, BacktestError, FakeProvider, MarketDataError
from finances_ai.market.history import AlpacaHistory, FakeHistory
from finances_ai.market.rotation import run_rotation
from finances_ai.market.studies import run_study
from finances_ai.market.trading_days import trading_days
from finances_ai.market.universe import FUNDS_2016, UNIVERSE
from finances_ai.study_models import StudyUniverse
from study_days import Market, daily, request

DAYS = trading_days(date(2026, 1, 2), date(2026, 5, 5))
APR_1, MAY_1, MAY_4, MAY_5 = (date(2026, *d) for d in ((4, 1), (5, 1), (5, 4), (5, 5)))


def monthly(*prices, days=None, missing=()):
    """A price for each month from January, with ``days`` naming (open, close) for single days."""
    days = days or {}
    return [
        daily(d, *days.get(d, (prices[d.month - 1],)))
        for d in DAYS
        if d not in missing and prices[d.month - 1] is not None
    ]


SPY = monthly(100, 100, 100, 100, 110)
AAA = monthly(100, 120, 100, 110, 105)
# Doubles in March, the month that is left out in April and counted in May.
BBB = monthly(100, 100, 200, 100, 150, days={MAY_5: (150, 160)})


def run(bars, *, universe=None, top=1, lookback=2, **overrides):
    names = universe or list(bars)
    fields = {
        "timeframe": "1Day",
        "start": DAYS[0],
        "end": DAYS[-1],
        "initial_cash": Decimal(10_000),
        **overrides,
    }
    listed = StudyUniverse(
        key="made_up",
        name="made up",
        chosen_on=date(2026, 12, 24),
        how="",
        caution="",
        symbols=names,
    )
    params = {"top": Decimal(top), "lookback": Decimal(lookback)}
    return run_rotation(request("momentum_rotation", **fields), params, Market(bars), listed)


def picks(result):
    return [(p.bought_on, p.symbols) for p in result.study.portfolio.picks]


def test_the_best_ranked_is_held_for_a_month_and_every_side_pays_its_costs():
    result = run({"SPY": SPY, "AAA": AAA, "BBB": BBB})

    assert picks(result) == [(APR_1, ["AAA"]), (MAY_1, ["BBB"])]
    whole = result.study.whole
    # April: 90 AAA at 110.11 and $1 leave 89.10. May: they sell at 104.895 less $1, for 9528.65.
    # 63 BBB at 150.15 and $1 leave 68.20, and end at 160: 10148.20.
    assert whole.total_return_pct == Decimal("1.48")
    assert result.metrics.final_equity == Decimal("10148.20")
    # All three equally. April: 33 SPY, 30 AAA and 33 BBB leave 87.10. On May 1 that is worth
    # 11817.10, so a part is 3939.03: 35 SPY, 37 AAA, 26 BBB. Seven BBB sell at 149.85, two SPY
    # cost 110.11 and seven AAA 105.105, $1 each time, which leaves 177.095. Then 3850 + 3885 +
    # 4160 makes 12072.095.
    assert whole.benchmark_return_pct == Decimal("20.72")
    # SPY alone: 99 at 100.10 and $1 leave 89.10, and 99 x 110 is 10890.
    assert whole.spy_return_pct == Decimal("9.79")
    first, second = result.trades
    assert first.reason_in == "AAA: ranked 1" and first.reason_out == "no longer chosen"
    assert first.entered_at == datetime(2026, 4, 1, 13, 30, tzinfo=UTC)
    # 9440.55 - 9909.90 - 2
    assert first.pnl == Decimal("-471.35") and first.quantity == 90
    assert "still held" in second.reason_out
    assert (result.symbol, result.study.portfolio.size, result.study.portfolio.top) == ("SPY", 3, 1)


def test_the_latest_month_is_not_read_and_neither_is_the_next():
    """BBB doubled in March and AAA fell. A rule that read March would have held BBB in April, and
    one that read April would have wanted neither. It holds AAA."""
    assert picks(run({"SPY": SPY, "AAA": AAA, "BBB": BBB}))[0] == (APR_1, ["AAA"])
    # The first of April cannot change April's choice, however far it moves.
    leap = monthly(100, 100, 200, 100, 150, days={APR_1: (900, 900)})
    assert picks(run({"SPY": SPY, "AAA": AAA, "BBB": leap}))[0] == (APR_1, ["AAA"])


def test_a_chosen_symbol_that_does_not_trade_leaves_its_part_in_cash():
    """Knowing on March 31 that AAA would not trade on April 1 is knowing too much."""
    halted = monthly(100, 120, 100, 110, 105, missing=(APR_1,))
    result = run({"SPY": SPY, "AAA": halted, "BBB": BBB})
    assert [t.reason_in for t in result.trades] == ["BBB: ranked 1"]
    assert result.trades[0].entered_at.date() == MAY_1
    assert any("did not trade on the morning" in w and "1 time" in w for w in result.warnings)


def test_one_to_be_sold_that_does_not_trade_is_sold_at_its_next_open():
    halted = monthly(100, 120, 100, 110, 105, missing=(MAY_1,), days={MAY_4: (99, 105)})
    result = run({"SPY": SPY, "AAA": halted, "BBB": BBB})
    sold = next(t for t in result.trades if t.reason_in.startswith("AAA"))
    assert sold.exited_at.date() == MAY_4
    assert sold.exit_price == Decimal("98.9010")
    # Its money was not there on May 1, so nothing was bought with it.
    assert not any(t.reason_in.startswith("BBB") for t in result.trades)


def test_a_missing_last_day_uses_the_close_just_before_it_and_a_stale_one_is_not_ranked():
    no_feb_27 = monthly(100, 120, 100, 110, 105, missing=(date(2026, 2, 27),))
    assert picks(run({"SPY": SPY, "AAA": no_feb_27, "BBB": BBB}))[0] == (APR_1, ["AAA"])
    gone = monthly(100, 120, None, None, None)
    assert picks(run({"SPY": SPY, "AAA": gone, "BBB": BBB}))[0] == (APR_1, ["BBB"])


def test_a_tie_goes_to_the_earlier_in_the_alphabet():
    result = run({"SPY": SPY, "ZZZ": AAA, "AAA": AAA, "BBB": BBB})
    assert picks(result)[0] == (APR_1, ["AAA"])


def test_a_symbol_with_too_little_history_waits_and_is_named():
    # It rose more than anything, and has no January to be measured from.
    young = monthly(None, 100, 900, 900, 900)
    result = run({"SPY": SPY, "AAA": AAA, "BBB": BBB, "NEW": young})
    assert picks(result) == [(APR_1, ["AAA"]), (MAY_1, ["NEW"])]
    assert any(w.startswith("NEW had too little history") for w in result.warnings)
    never = run({"SPY": SPY, "AAA": AAA, "BBB": BBB}, universe=["SPY", "AAA", "BBB", "GONE"])
    assert "There were no prices at all for GONE." in never.warnings


def test_the_first_thing_said_is_that_the_names_were_picked_afterwards():
    result = run({"SPY": SPY, "AAA": AAA, "BBB": BBB})
    assert "written down in 2026" in result.warnings[0]
    assert "are missing" in result.warnings[0] and "flatters it" in result.warnings[0]
    assert result.study.cautions[0] == result.warnings[0]
    text = " ".join(result.warnings)
    assert "Holding all 3 equally returned 20.72%" in text
    assert "Holding SPY alone returned 9.79%" in text
    assert "The choosing adds nothing" in text
    assert "rise and fall together" in text


def test_parts_too_small_for_a_share_are_said():
    result = run({"SPY": SPY, "AAA": AAA, "BBB": BBB}, initial_cash=Decimal(250))
    assert any(
        w.startswith("Holding all of them had") and "more starting cash" in w
        for w in result.warnings
    )


def test_what_cannot_be_rotated_is_a_sentence():
    bars = {"SPY": SPY, "AAA": AAA, "BBB": BBB}
    with pytest.raises(BacktestError, match="is not run on AAPL. It is kept under SPY"):
        run(bars, symbol="AAPL")
    with pytest.raises(BacktestError, match="Only 4 finished months .* needs at least 13"):
        run(bars, lookback=12)
    with pytest.raises(BacktestError, match="Holding 2 of 3 is not a choice.* Hold at most 1"):
        run(bars, top=2)


def test_the_whole_fixed_list_on_fake_bars_adds_up():
    req = request(
        "momentum_rotation",
        timeframe="1Day",
        start=date(2023, 1, 3),
        end=date(2025, 12, 30),
        initial_cash=Decimal(1_000_000),
        commission_per_order=Decimal(0),
        out_of_sample_fraction=Decimal("0.3"),
    )
    history = FakeHistory(FakeProvider())
    result = run_study(req, history)
    study = result.study
    assert result.warnings[0].startswith("These bars are fake")
    assert "written down in" in result.warnings[1]
    assert study.portfolio.size == len(UNIVERSE.symbols) and study.portfolio.top == 5
    # January 2024 is the first with a close twelve months before it.
    assert study.portfolio.picks[0].bought_on == date(2024, 2, 1)
    assert all(len(set(p.symbols)) == 5 for p in study.portfolio.picks)
    assert sum(y.days for y in study.years) == study.whole.days == sum(d.days for d in study.days)
    assert result.equity_curve[-1].equity == result.metrics.final_equity
    assert result.metrics.benchmark_return_pct == study.whole.benchmark_return_pct
    assert result.out_of_sample.total_return_pct == study.out_of_sample.total_return_pct
    assert study.whole.total_gross_return_pct > study.whole.total_return_pct
    assert not any("more starting cash" in w for w in result.warnings)


FUNDS_REQUEST = request(
    "momentum_rotation",
    timeframe="1Day",
    start=date(2023, 1, 3),
    end=date(2025, 12, 30),
    initial_cash=Decimal(1_000_000),
)


def test_the_funds_are_their_own_benchmark_and_say_how_they_were_chosen():
    history = FakeHistory(FakeProvider())
    result = run_study(FUNDS_REQUEST, history, FUNDS_2016)
    held = result.study.portfolio
    assert (held.size, held.top, held.holds) == (21, 5, "funds")
    assert {s for p in held.picks for s in p.symbols} <= set(FUNDS_2016.symbols)
    assert result.params["universe"] == result.study.universe == "funds_2016"
    # The benchmark is this list and not the choosing: another ``top`` leaves it alone, and the
    # other list does not. SPY is SPY on both.
    top_1 = FUNDS_REQUEST.model_copy(update={"params": {"top": Decimal(1)}})
    again = run_study(top_1, history, FUNDS_2016)
    whole = result.study.whole
    assert whole.benchmark_return_pct == again.study.whole.benchmark_return_pct
    on_fifty = run_study(FUNDS_REQUEST, history)
    assert whole.benchmark_return_pct != on_fifty.study.whole.benchmark_return_pct
    assert whole.spy_return_pct == on_fifty.study.whole.spy_return_pct

    text = " ".join(result.warnings)
    assert result.warnings[1] == FUNDS_2016.caution and text.count(FUNDS_2016.caution) == 1
    assert "hindsight is small, but it is not zero" in text and "closed since are missing" in text
    assert "what trades most today" not in text
    assert "olding all 21 funds equally" in text
    assert "rank all 21 funds by" in result.study.rule
    # The default is not named, so runs kept from before there were two lists match it.
    assert "universe" not in on_fifty.params and on_fifty.study.universe is None
    assert on_fifty.study.portfolio.holds is None


def test_more_than_half_of_the_funds_is_refused_before_anything_is_read():
    asked = FUNDS_REQUEST.model_copy(update={"params": {"top": Decimal(11)}})
    history = FakeHistory(FakeProvider())
    with pytest.raises(BacktestError, match="Holding 11 of 21 funds .* Hold at most 10"):
        run_study(asked, history, FUNDS_2016)
    assert history.requests == 0


def test_a_refusal_names_the_symbol_it_stopped_at():
    class Broken(Market):
        def pages(self, symbol, timeframe, start, end):
            if symbol == "AAA":
                raise MarketDataError("Alpaca answered 503")
            yield self.bars[symbol]

    listed = StudyUniverse(
        key="made_up",
        name="",
        chosen_on=date(2026, 12, 24),
        how="",
        caution="",
        symbols=["SPY", "AAA"],
    )
    with pytest.raises(MarketDataError, match="AAA, 2 of 2: Alpaca answered 503"):
        run_rotation(
            request("momentum_rotation", timeframe="1Day"),
            {"top": Decimal(1), "lookback": Decimal(2)},
            Broken({"SPY": SPY}),
            listed,
        )


def test_symbols_read_together_share_one_budget():
    """The API waits ten minutes for the whole list, not for each symbol of it."""
    at = [0.0]
    body = {"bars": [{"t": "2026-01-02T05:00:00Z", "o": 1, "h": 1, "l": 1, "c": 1, "v": 1}]}

    def answer(_):
        at[0] += 200
        return httpx.Response(200, json=body)

    def read(together):
        at[0] = 0.0
        provider = AlpacaProvider("k", "s", transport=httpx.MockTransport(answer))
        history = AlpacaHistory(provider, elapsed=lambda: at[0], together=together)
        for symbol in ("A", "B", "C", "D"):
            list(history.pages(symbol, "1Day", date(2026, 1, 2), date(2026, 1, 9)))

    read(False)
    with pytest.raises(MarketDataError, match="longer than 8 minutes"):
        read(True)
