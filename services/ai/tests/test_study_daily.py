"""The studies that read a bar a day (D-19), on bars whose answer was worked out by hand.

Every request here starts with $1,000, 10 bps of slippage and $1 an order.
"""

from dataclasses import replace
from datetime import UTC, date, datetime
from decimal import Decimal

import pytest
from fastapi.testclient import TestClient

from finances_ai.app import app
from finances_ai.market import BacktestError, FakeProvider
from finances_ai.market.allocation import KINDS as PARTS
from finances_ai.market.daily_studies import RULES, daily_bars
from finances_ai.market.history import FakeHistory
from finances_ai.market.rotation import Prices
from finances_ai.market.strategies import catalog_entry, resolve_params
from finances_ai.market.studies import run_study
from finances_ai.market.trading_days import trading_days
from study_days import Market, daily, request


def bars_from(start, *prices):
    """(open, close) for each trading day from ``start``."""
    days = trading_days(start, date(start.year + 1, 12, 31))
    return [daily(day, *p) for day, p in zip(days, prices, strict=False)]


def run(kind, bars, **overrides):
    start, end = bars[0].ts.date(), bars[-1].ts.date()
    fields = {"timeframe": "1Day", "start": start, "end": end, **overrides}
    fields["params"] = {k: Decimal(str(v)) for k, v in fields.get("params", {}).items()}
    return run_study(request(kind, **fields), Market({"SPY": bars}))


def counts(result) -> dict[str, int]:
    return {d.label: d.days for d in result.study.days}


# --- two-day RSI pullback -------------------------------------------------------------------------

JAN_5 = date(2026, 1, 5)
SHORT = {"average": 3, "exit_average": 2, "oversold": 80}
# Closes 100, 110, 130, 125. The changes are +10, +20, -5, so Wilder's 2-day average gain is 15 then
# 7.5, and his average loss 0 then 2.5: an RSI of 100 - 100 / (1 + 3) = 75. The 3-day average is
# 121.67. So day 4 closes at 125, above it, with an RSI under 80, and day 5's open is the buy.
PULLBACK = [
    (100, 100), (105, 110), (120, 130), (129, 125),
    (124, 120),  # below its 2-day average of 122.50: kept
    (119, 126),  # above its 2-day average of 123: sold at the next open
    (128, 127),  # RSI 75.8 and above the average again, on the last day
]  # fmt: skip


def test_rsi_buys_the_open_after_the_signal_and_sells_the_open_after_the_exit():
    result = run("rsi2_reversion", bars_from(JAN_5, *PULLBACK), params=SHORT)

    (trade,) = result.trades
    # 124 plus 10 bps is 124.124: 999 / 124.124 is 8 shares, 992.992 + 1 = 993.992.
    # 128 less 10 bps is 127.872: 1022.976 - 1 = 1021.976. The gain is 27.984.
    assert trade.entry_price == Decimal("124.1240") and trade.quantity == 8
    assert trade.exit_price == Decimal("127.8720") and trade.pnl == Decimal("27.98")
    assert trade.entered_at == datetime(2026, 1, 9, 14, 30, tzinfo=UTC)
    assert trade.exited_at == datetime(2026, 1, 13, 14, 30, tzinfo=UTC)
    assert trade.reason_in == "2-day RSI 75.0"
    whole = result.study.whole
    assert whole.days == 4 and whole.total_return_pct == Decimal("2.80")
    # Hold buys day 4's open at 129.129: 7 shares leave 95.096, and 7 x 127 is 889.
    assert whole.benchmark_return_pct == Decimal("-1.59")
    # The rule stood at 6.008 + 8 x 120 = 966.008. Hold stood at 95.096 + 7 x 120 = 935.096.
    assert whole.max_drawdown_pct == Decimal("3.40")
    assert whole.benchmark_max_drawdown_pct == Decimal("6.49")
    assert whole.exposure_pct == Decimal("50.00")  # two of the four days
    assert result.metrics.exposure_pct == Decimal("50.00")
    assert any("held shares on 50.00% of the days" in w for w in result.warnings)
    assert any("3.40%, against 6.49% for buy and hold" in w for w in result.warnings)


def test_an_rsi_signal_on_the_last_bar_has_no_open_to_buy():
    assert counts(run("rsi2_reversion", bars_from(JAN_5, *PULLBACK), params=SHORT)) == {
        "Pulled back: bought at the next open": 1,
        "Held the shares": 2,
        "Pulled back on the last day, with no next open to buy at": 1,
    }


def test_rsi_cannot_dodge_a_fall_it_has_not_seen():
    """Day 5 opens at 124 and falls to 60. Only a rule that read day 5 would have stayed out, or
    have been bought at day 4's 125 close, which was gone by the time the signal was known."""
    crash = [*PULLBACK[:4], (124, 60), (60, 61), (61, 61)]
    (trade,) = run("rsi2_reversion", bars_from(JAN_5, *crash), params=SHORT).trades
    assert trade.entry_price == Decimal("124.1240")
    assert trade.pnl < 0


def test_rsi_needs_the_close_above_the_long_average():
    # A slide: the RSI is under 80 every day and the close is never above its average.
    slide = [(p, p) for p in (130, 120, 110, 100, 90, 80, 70)]
    result = run("rsi2_reversion", bars_from(JAN_5, *slide), params=SHORT)
    assert result.trades == []
    assert counts(result) == {"Pulled back, but not above the long average: did not buy": 4}


def test_the_rsi_is_warm_before_the_first_day_scored():
    # A 4-day RSI exists on day 5, so day 6 is the first that could be a buy, whatever the averages.
    result = run(
        "rsi2_reversion",
        bars_from(JAN_5, *[(p, p) for p in (100, 90, 80, 95, 94, 96, 97, 98)]),
        params={"period": 4, "average": 2, "exit_average": 2, "oversold": 99},
    )
    assert result.study.whole.days == 3


@pytest.mark.parametrize("kind", ["rsi2_reversion", "trend_200"])
def test_too_little_history_for_the_average_is_refused(kind):
    with pytest.raises(BacktestError, match="Only 7 trading days of bars for SPY.*at least 202"):
        run(kind, bars_from(JAN_5, *PULLBACK))


def test_a_late_start_is_said():
    warnings = run("rsi2_reversion", bars_from(JAN_5, *PULLBACK), params=SHORT).warnings
    assert any(
        "needs 3 days of prices first, so the test begins on Jan 8, 2026" in w for w in warnings
    )
    listed_late = run(
        "rsi2_reversion", bars_from(JAN_5, *PULLBACK), params=SHORT, start=date(2025, 1, 2)
    )
    assert any(w.startswith("Prices begin on Jan 5, 2026") for w in listed_late.warnings)


# --- overnight only -------------------------------------------------------------------------------

NIGHTS = [(99, 100), (102, 101), (103, 100)]


def test_overnight_buys_the_close_and_sells_the_open_before_and_after_costs():
    result = run("overnight_hold", bars_from(JAN_5, *NIGHTS))

    first, second = result.trades
    # 100.10 buys 9 for 901.90. 101.898 x 9 - 1 = 916.082, which leaves 1014.182.
    assert (first.quantity, first.pnl) == (9, Decimal("14.18"))
    assert first.entered_at == datetime(2026, 1, 5, 21, 0, tzinfo=UTC)
    assert first.exited_at == datetime(2026, 1, 6, 14, 30, tzinfo=UTC)
    # 101.101 buys 10 for 1012.01. 102.897 x 10 - 1 = 1027.97, which leaves 1030.142.
    assert (second.quantity, second.pnl) == (10, Decimal("15.96"))
    whole = result.study.whole
    assert whole.total_return_pct == Decimal("3.01")
    # With no costs 10 shares make 20 and then 10 more make 20.
    assert whole.total_gross_return_pct == Decimal("4.00")
    # Hold buys the same first close: 98.10 + 9 x 100 = 998.10.
    assert whole.benchmark_return_pct == Decimal("-0.19")
    assert result.metrics.day_trades == 0


def test_the_mirror_is_beside_it():
    result = run("overnight_hold", bars_from(JAN_5, *NIGHTS))
    night, day = result.study.readings
    assert night.total_return_pct == result.study.whole.total_return_pct
    assert day.label == "The mirror: open to close" and day.trades == 2
    # No costs: 9 x (101 - 102) leaves 991, and 9 x (100 - 103) leaves 964.
    assert day.total_gross_return_pct == Decimal("-3.60")
    assert any(
        w.startswith("Before costs it made 4.00%, and after costs 3.01%.") and "-3.60% before" in w
        for w in result.warnings
    )
    assert any("mirror" in line and "uses intraday margin" in line for line in result.study.handling)


def test_a_gain_every_night_can_still_be_a_loss_after_costs():
    prices = [(Decimal(100) + Decimal(i) / 20, Decimal(100) + Decimal(i) / 20) for i in range(60)]
    result = run(
        "overnight_hold",
        bars_from(JAN_5, *prices),
        initial_cash=Decimal(100_000),
        commission_per_order=Decimal(0),
        slippage_bps=Decimal(5),
    )
    assert result.study.whole.total_gross_return_pct > 2
    assert result.study.whole.total_return_pct < -2
    assert any(w.startswith("The move does not cover its cost") for w in result.warnings)


def test_overnight_holds_through_the_night_that_falls():
    """A rule that knew the next open would skip the first night. This one is in it."""
    result = run("overnight_hold", bars_from(JAN_5, (100, 100), (50, 51), (52, 52), (53, 53)))
    assert len(result.trades) == 3
    assert result.trades[0].pnl < -400


# --- the turn of the month ------------------------------------------------------------------------

# March 29, 2024 was Good Friday, so March ended on Thursday the 28th. April's third trading day is
# Wednesday the 3rd.
MARCH_25 = date(2024, 3, 25)
TURN = [
    (95, 95), (96, 96), (97, 97), (98, 100),  # the 28th closes at 100
    (101, 102), (103, 104), (90, 110),  # the 3rd closes at 110
    (50, 50), (50, 50), (50, 50),
]  # fmt: skip


def test_a_holiday_at_the_months_end_moves_the_buy_to_the_day_before():
    result = run("turn_of_month", bars_from(MARCH_25, *TURN))

    (trade,) = result.trades
    assert trade.entered_at == datetime(2024, 3, 28, 20, 0, tzinfo=UTC)
    assert trade.exited_at == datetime(2024, 4, 3, 20, 0, tzinfo=UTC)
    # 9 at 100.10 plus 1 leaves 98.10. 9 at 109.89 less 1 is 988.01. Together 1086.11.
    assert trade.pnl == Decimal("86.11")
    assert result.study.whole.total_return_pct == Decimal("8.61")
    assert result.study.whole.exposure_pct == Decimal("33.33")  # 3 of 9 days
    assert counts(result) == {"In cash": 6, "Held the shares": 3}


def test_a_missing_last_day_is_not_noticed_a_day_early():
    """With no bar on the 28th, the 27th looks like March's last day, but only from April."""
    bars = bars_from(MARCH_25, *TURN)
    result = run("turn_of_month", bars[:3] + bars[4:])
    assert result.trades == []
    assert any("last trading day of 1 month, so nothing was bought" in w for w in result.warnings)


def test_a_missing_third_day_sells_at_the_next_open():
    bars = bars_from(MARCH_25, *TURN)
    (trade,) = run("turn_of_month", bars[:6] + bars[7:]).trades
    assert trade.exited_at == datetime(2024, 4, 4, 13, 30, tzinfo=UTC)
    assert "sold at the next open" in trade.reason_out


def test_the_turn_at_the_end_of_the_data():
    bars = bars_from(MARCH_25, *TURN)
    # The last bar is the buy. There is no day to hold it, so nothing is bought.
    assert run("turn_of_month", bars[:4]).trades == []
    # One day later it is held, and valued at that close with nothing paid to sell.
    result = run("turn_of_month", bars[:5])
    assert result.trades[0].exit_price == Decimal(102)
    assert any("was not sold" in w for w in result.warnings)


def test_a_turn_across_new_year():
    # January 1 is a holiday, so the third trading day of 2026 is Tuesday the 6th.
    (trade,) = run("turn_of_month", bars_from(date(2025, 12, 29), *[(100, 100)] * 8)).trades
    assert trade.entered_at.date() == date(2025, 12, 31)
    assert trade.exited_at.date() == date(2026, 1, 6)


# --- the trend ------------------------------------------------------------------------------------

JAN_28 = date(2026, 1, 28)


def trend_bars():
    """January ends at 106, above its 3-day average of 102. February opens at 107, falls to 90 the
    next day and stays there, and March opens at 91."""
    out = []
    for day in trading_days(JAN_28, date(2026, 3, 4)):
        if day == date(2026, 1, 30):
            out.append(daily(day, 100, 106))
        elif day.month == 1:
            out.append(daily(day, 100))
        elif day == date(2026, 2, 2):
            out.append(daily(day, 107))
        else:
            out.append(daily(day, 90 if day.month == 2 else 91))
    return out


def test_the_trend_is_looked_at_once_a_month_and_filled_the_next_morning():
    result = run("trend_200", trend_bars(), params={"average": 3})

    (trade,) = result.trades
    # 107.107 buys 9 for 964.963 and leaves 35.037. 90.909 x 9 - 1 = 817.181. Together 852.218.
    assert trade.entered_at == datetime(2026, 2, 2, 14, 30, tzinfo=UTC)
    assert trade.exited_at == datetime(2026, 3, 2, 14, 30, tzinfo=UTC)
    whole = result.study.whole
    assert whole.total_return_pct == Decimal("-14.78")
    assert whole.benchmark_return_pct == Decimal("-14.60")  # 35.037 + 9 x 91
    # Both stood at 35.037 + 9 x 90 = 845.037. The rule promised a smaller fall and did not have one.
    assert whole.max_drawdown_pct == whole.benchmark_max_drawdown_pct == Decimal("15.50")
    assert any(w.startswith("It did not do what it claims") for w in result.warnings)


def test_the_trend_cannot_leave_before_the_month_is_over():
    """The fall is on February 3. A rule reading ahead would not have bought at 107 at all, and one
    looking every day would have been out on the 4th."""
    (trade,) = run("trend_200", trend_bars(), params={"average": 3}).trades
    assert trade.entry_price == Decimal("107.1070") and trade.exit_price == Decimal("90.9090")


def test_a_holding_that_crosses_new_year_is_scored_in_both_years():
    days = trading_days(date(2025, 10, 27), date(2026, 2, 27))
    rising = [daily(day, 100 + i, 101 + i) for i, day in enumerate(days)]
    result = run("trend_200", rising, params={"average": 2}, out_of_sample_fraction=Decimal("0.4"))
    assert result.study.whole.trades == 1
    assert [(y.label, y.trades) for y in result.study.years] == [("2025", 1), ("2026", 1)]
    # Always in, so in every part it is buy and hold to the cent.
    for part in (*result.study.years, result.study.in_sample, result.study.out_of_sample):
        assert part.total_return_pct == part.benchmark_return_pct
        assert part.exposure_pct == Decimal("100.00")
    assert not any("was in cash" in w for w in result.warnings)


# --- every daily rule -----------------------------------------------------------------------------


@pytest.mark.parametrize("kind", RULES)
def test_nothing_decided_by_a_day_changes_when_every_later_price_does(kind):
    """The test for reading ahead: replace the future, and what was done before it must stand."""
    pages = FakeHistory(FakeProvider()).pages("AAPL", "1Day", date(2024, 1, 2), date(2025, 12, 30))
    bars = daily_bars(pages)
    params = resolve_params(kind, {"average": Decimal(20)} if kind[:3] in ("rsi", "tre") else {})
    before = RULES[kind](bars, params).spans
    ends = [i for i in range(60, 400) if bars[i].day.month != bars[i + 1].day.month]
    for cut in (*ends, *range(60, 400, 37)):
        # A buy or a sale at the open of the day after the cut was decided at the cut.
        known = 2 * (cut + 1)
        for times in (Decimal(3), Decimal("0.3")):
            changed = bars[: cut + 1] + [
                replace(b, first_open=b.first_open * times, last=b.last * times)
                for b in bars[cut + 1 :]
            ]
            after = RULES[kind](changed, params).spans
            assert decided(before, known) == decided(after, known)
        assert decided(before, known)[0]


@pytest.mark.parametrize("kind", PARTS)
def test_no_months_shares_change_when_every_later_price_does(kind):
    """The same test for the rules that share the money out among a few funds."""
    history = FakeHistory(FakeProvider())
    bars = {
        fund: daily_bars(history.pages(fund, "1Day", date(2024, 1, 2), date(2025, 12, 30)))
        for fund in catalog_entry(kind).funds
    }
    params = resolve_params(kind, {})
    before = PARTS[kind].parts(Prices.of(bars), params)
    days = bars["SPY"]
    ends = [i for i in range(220, 480) if days[i].day.month != days[i + 1].day.month]
    changes = 0
    for cut in (*ends, *range(220, 480, 37)):
        for times in (Decimal(3), Decimal("0.3")):
            # The odd days more than the even ones, or no swing and no trend would change.
            changed = {
                fund: rows[: cut + 1]
                + [
                    replace(b, first_open=b.first_open * by, last=b.last * by)
                    for n, b in enumerate(rows[cut + 1 :])
                    for by in (times + n % 2,)
                ]
                for fund, rows in bars.items()
            }
            after = PARTS[kind].parts(Prices.of(changed), params)
            # The day after the cut trades on what was decided at the cut.
            assert upto(before, cut + 1) == upto(after, cut + 1) != {}
            changes += before != after
    # The new prices did change what came later, or this would prove nothing.
    assert changes > 10


def upto(parts, day):
    return {i: shares for i, shares in parts.items() if i <= day}


def decided(spans, known):
    bought = [s.start for s in spans if s.start <= known]
    return bought, [s.end for s in spans if s.end is not None and s.end <= known]


@pytest.mark.parametrize("kind", RULES)
def test_a_long_fake_study_adds_up(kind):
    req = request(
        kind,
        symbol="AAPL",
        timeframe="1Day",
        start=date(2020, 1, 2),
        end=date(2026, 11, 30),
        initial_cash=Decimal(10000),
        out_of_sample_fraction=Decimal("0.3"),
    )
    result = run_study(req, FakeHistory(FakeProvider()))
    study = result.study
    assert result.warnings[0].startswith("These bars are fake")
    assert sum(y.days for y in study.years) == study.whole.days == sum(d.days for d in study.days)
    assert study.in_sample.days + study.out_of_sample.days == study.whole.days
    assert result.equity_curve[-1].equity == result.metrics.final_equity
    assert 0 < study.whole.exposure_pct <= 100
    assert result.in_sample.total_return_pct == study.in_sample.total_return_pct
    assert result.metrics.max_drawdown_pct == study.whole.max_drawdown_pct
    assert all(c in result.warnings for c in study.cautions)
    assert any("largest drop" in w for w in result.warnings)


def test_a_daily_rule_reads_daily_bars_only():
    with pytest.raises(BacktestError, match="reads 1Day bars"):
        run("trend_200", trend_bars(), timeframe="15Min")


def test_the_catalog_and_the_endpoint_have_the_new_rules(monkeypatch):
    client = TestClient(app)
    catalog = {c["kind"]: c for c in client.get("/strategies").json()}
    for kind in (*RULES, *PARTS, "momentum_rotation"):
        assert catalog[kind]["study"] and catalog[kind]["timeframe"] == "1Day"
        assert catalog[kind]["portfolio"] is (kind not in RULES)
        assert bool(catalog[kind]["funds"]) is (kind in PARTS)
    assert catalog["dip_in_uptrend"]["timeframe"] is None
    assert catalog["momentum_rotation"]["initial_cash"] == "1000000"

    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    ran = client.post(
        "/studies",
        json={"strategy": "overnight_hold", "symbol": "AAPL", "timeframe": "1Day",
              "start": "2026-01-05", "end": "2026-10-30"},
    )  # fmt: skip
    assert ran.status_code == 200, ran.text
    assert ran.json()["study"]["whole"]["total_gross_return_pct"]
