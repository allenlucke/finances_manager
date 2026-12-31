"""The two rules that share the money out among their own funds (D-19), worked out by hand.

Every request starts with $10,000, 10 bps of slippage and $1 an order. Prices are flat within a
month unless a day is named.
"""

from datetime import date
from decimal import Decimal

import pytest
from fastapi.testclient import TestClient

from finances_ai.app import app
from finances_ai.market import BacktestError, FakeProvider
from finances_ai.market.allocation import run_allocation, yearly_swing
from finances_ai.market.history import FakeHistory
from finances_ai.market.strategies import catalog_entry, resolve_params
from finances_ai.market.studies import run_study
from finances_ai.market.trading_days import trading_days
from finances_ai.market.universe import FUNDS_2016
from study_days import Market, daily, request

DAYS = trading_days(date(2026, 1, 2), date(2026, 3, 31))
JAN_28, JAN_29, JAN_30 = (date(2026, 1, d) for d in (28, 29, 30))
FEB_2, MAR_2, MAR_31 = date(2026, 2, 2), date(2026, 3, 2), date(2026, 3, 31)


def monthly(jan, feb, mar, days=None, since=None):
    """A price for each month, with ``days`` naming single ones."""
    days = days or {}
    prices = (jan, feb, mar)
    return [daily(d, days.get(d, prices[d.month - 1])) for d in DAYS if since is None or d >= since]


def run(kind, bars, params, **overrides):
    fields = {
        "timeframe": "1Day",
        "start": DAYS[0],
        "end": DAYS[-1],
        "initial_cash": Decimal(10_000),
        **overrides,
    }
    return run_allocation(request(kind, **fields), params, Market(bars))


def picks(result):
    return [(p.bought_on, p.symbols, p.parts) for p in result.study.portfolio.picks]


# --- volatility managed ---------------------------------------------------------------------------

# Over January's last two sessions SPY went up 10% and down 10%. Over n - 1 those two moves spread
# by the root of 0.02, and over a year by the root of 0.02 x 252 = 5.04, which is 224.5%.
SWING = Decimal("5.04").sqrt()
ROUGH = {JAN_28: 100, JAN_29: 110, JAN_30: 99}
# Half of that, so half of the money.
HALF = {"target": 100 * SWING / 2, "window": Decimal(2)}
BIL = monthly(50, 50, 50)


def test_the_swing_is_over_n_less_one_and_put_over_a_year():
    assert yearly_swing([Decimal("0.1"), Decimal("-0.1")]) == pytest.approx(SWING)


def test_half_is_held_after_a_rough_month_and_never_more_than_all_after_a_calm_one():
    spy = monthly(100, 100, 100, {**ROUGH, MAR_31: 120})
    result = run("volatility_managed", {"SPY": spy, "BIL": BIL}, HALF)

    # February did not move at all, and all of the money is the most there is.
    assert picks(result) == [
        (FEB_2, ["SPY", "BIL"], [Decimal("50.00"), Decimal("50.00")]),
        (MAR_2, ["SPY"], [Decimal("100.00")]),
    ]
    # February: 49 SPY at 100.10 and 99 BIL at 50.05, $1 each, leave 138.15. March: the BIL sell at
    # 49.95 less $1, for 5082.20 in cash, and 50 more SPY and $1 leave 76.20. 99 x 120 is 11880.
    assert result.metrics.final_equity == Decimal("11956.20")
    whole = result.study.whole
    assert whole.total_return_pct == Decimal("19.56")
    # SPY alone from the same open: 99 at 100.10 and $1 leave 89.10.
    assert whole.benchmark_return_pct == Decimal("19.69")
    # It is its own market, so SPY is not said a second time.
    assert whole.spy_return_pct is None and whole.spy_max_drawdown_pct is None
    assert whole.exposure_pct == Decimal("100.00")
    held = result.study.portfolio
    assert (held.held, held.against, held.size) == ("SPY and BIL", "SPY alone", 1)
    assert result.symbol == "SPY"
    assert result.trades[0].reason_in == "BIL: 50.00% of the money"


def test_what_it_cannot_do_is_said_first_and_its_drop_and_ride_next():
    # SPY falls by half in February, with half of the money in it.
    spy = monthly(100, 50, 50, {**ROUGH, FEB_2: 100})
    result = run("volatility_managed", {"SPY": spy, "BIL": BIL}, HALF)
    whole = result.study.whole
    assert whole.max_drawdown_pct < whole.benchmark_max_drawdown_pct
    first, drop, ride, in_bills = result.warnings[:4]
    assert first.startswith("This rule cannot return more than holding in a rising market")
    assert drop == (
        f"The largest drop from a high was {whole.max_drawdown_pct}%, against "
        f"{whole.benchmark_max_drawdown_pct}% for holding SPY alone, measured at each day's close."
    )
    assert ride.startswith("How bumpy the ride was") and "Lower is smoother" in ride
    assert "was in BIL" in in_bills
    text = " ".join(result.warnings)
    assert "published in 2017" in text and "in 2020" in text
    assert "It did not do" not in text and "Sharpe" not in text and "earns nothing" not in text

    # In a month that only rose it fell no less, and says so.
    calm = run(
        "volatility_managed", {"SPY": monthly(100, 100, 100, ROUGH), "BIL": BIL}, HALF
    ).warnings
    assert "So it did not do what it is for" in calm[2]


# --- trend allocation -----------------------------------------------------------------------------

FIVE = {
    "SPY": monthly(100, 110, 110, {MAR_31: 121}),
    "EFA": monthly(100, 90, 90),
    # At its average is not above it.
    "IEF": monthly(100, 100, 100),
    "VNQ": monthly(50, 60, 60),
    "DBC": monthly(25, 20, 20),
    "BIL": BIL,
}
TWO_MONTHS = {"months": Decimal(2)}


def test_a_fund_above_its_average_keeps_its_fifth_and_the_rest_sit_in_bills():
    result = run("trend_allocation", FIVE, TWO_MONTHS)
    fifth = Decimal("20.00")
    assert picks(result) == [(MAR_2, ["SPY", "VNQ", "BIL"], [fifth, fifth, Decimal("60.00")])]
    # 18 SPY at 110.11, 33 VNQ at 60.06, 119 BIL at 50.05 and $3 leave 77.09. SPY ends at 121.
    assert result.metrics.final_equity == Decimal("10185.09")
    whole = result.study.whole
    # All five: 18 SPY, 22 EFA at 90.09, 19 IEF at 100.10, 33 VNQ, 99 DBC at 20.02 and $5 leave
    # 165.18, and are worth 10018 at the end.
    assert whole.benchmark_return_pct == Decimal("1.83")
    assert whole.total_return_pct == Decimal("1.85")
    # 90 SPY at 110.11 and $1 leave 89.10.
    assert whole.spy_return_pct == Decimal("9.79")
    held = result.study.portfolio
    assert (held.size, held.holds, held.against) == (5, "funds", None)

    text = " ".join(result.warnings)
    assert result.warnings[0].startswith("The five funds stand for the five markets")
    assert "Holding SPY alone returned 9.79%" in text
    assert "for holding all 5 funds equally" in text
    assert "no long bear market" in text and "In 2022 bonds fell" in text
    assert "is three tries" in text and "published in 2007" in text


def test_with_nothing_above_its_average_it_is_all_in_bills_and_those_days_are_not_days_in():
    falling = {fund: monthly(100, 90, 80) for fund in FIVE}
    result = run("trend_allocation", {**falling, "BIL": BIL}, TWO_MONTHS)
    assert picks(result) == [(MAR_2, ["BIL"], [Decimal("100.00")])]
    assert result.study.whole.exposure_pct == Decimal("0.00")
    assert not any("earns nothing" in w for w in result.warnings)


# --- both -----------------------------------------------------------------------------------------


def test_a_fund_with_no_prices_at_the_start_is_refused_by_name():
    with pytest.raises(BacktestError, match="no prices for DBC .* needs all of its funds"):
        run("trend_allocation", {**FIVE, "DBC": []}, TWO_MONTHS)
    late = {**FIVE, "VNQ": monthly(50, 60, 60, since=FEB_2)}
    with pytest.raises(BacktestError, match="Prices for VNQ begin on Feb 2, 2026, after the other"):
        run("trend_allocation", late, TWO_MONTHS)


def test_what_cannot_be_run_is_a_sentence():
    with pytest.raises(BacktestError, match="is not run on AAPL. It is kept under SPY"):
        run("trend_allocation", FIVE, TWO_MONTHS, symbol="AAPL")
    with pytest.raises(BacktestError, match="needs 10 finished months"):
        run("trend_allocation", FIVE, {"months": Decimal(10)})
    with pytest.raises(BacktestError, match="Only 0 trading days of SPY prices"):
        run("volatility_managed", {}, HALF)
    asked = request("trend_allocation", timeframe="1Day")
    with pytest.raises(BacktestError, match="its own funds, so it takes no list"):
        run_study(asked, Market(FIVE), FUNDS_2016)


@pytest.mark.parametrize("kind", ["volatility_managed", "trend_allocation"])
def test_a_long_fake_study_adds_up(kind):
    req = request(
        kind,
        timeframe="1Day",
        start=date(2020, 1, 2),
        end=date(2026, 11, 30),
        initial_cash=Decimal(1_000_000),
        out_of_sample_fraction=Decimal("0.3"),
    )
    result = run_study(req, FakeHistory(FakeProvider()))
    study = result.study
    assert result.warnings[0].startswith("These bars are fake")
    assert result.warnings[1] == study.cautions[0]
    assert all(c in result.warnings for c in study.cautions)
    assert sum(y.days for y in study.years) == study.whole.days == sum(d.days for d in study.days)
    assert study.in_sample.days + study.out_of_sample.days == study.whole.days
    assert result.equity_curve[-1].equity == result.metrics.final_equity
    assert result.metrics.benchmark_return_pct == study.whole.benchmark_return_pct
    assert result.out_of_sample.total_return_pct == study.out_of_sample.total_return_pct
    assert study.whole.total_gross_return_pct > study.whole.total_return_pct
    assert result.params == resolve_params(kind, {}) and study.universe is None
    assert not any("more starting cash" in w for w in result.warnings)
    funds = set(catalog_entry(kind).funds)
    for month in study.portfolio.picks:
        assert set(month.symbols) <= funds
        assert abs(sum(month.parts) - 100) <= Decimal("0.02")


def test_the_endpoint_runs_one(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    ran = TestClient(app).post(
        "/studies",
        json={"strategy": "volatility_managed", "symbol": "SPY", "timeframe": "1Day",
              "start": "2026-01-05", "end": "2026-10-30"},
    )  # fmt: skip
    assert ran.status_code == 200, ran.text
    assert ran.json()["study"]["portfolio"]["against"] == "SPY alone"
