"""Close and overnight agree (D-19), on days whose answer was worked out by hand."""

from datetime import UTC, date, datetime, timedelta
from decimal import Decimal

import pytest

from finances_ai.market import BacktestError
from finances_ai.market.studies import run_study
from study_days import MON, TUE, WED, HandBuilt, bar, request, session


def counts(result) -> dict[str, int]:
    return {d.label: d.days for d in result.study.days}


def run(*days, **overrides):
    return run_study(request(**overrides), HandBuilt(*days))


# Monday rises 98 to 100 and trades at 101 before Tuesday's open. Tuesday opens at 100 and is 102
# at 9:45, then goes nowhere: open 100, close 102. Wednesday trades at 101 before the open, below
# Tuesday's 102 close, so Wednesday's two moves disagree.
UP_MONDAY = session(MON, 98, close=100)
TUESDAY = session(TUE, 100, 102, pre=101)
WEDNESDAY = session(WED, 101, 100, pre=101)


def test_both_up_buys_the_open_and_sells_at_945_after_costs():
    result = run(UP_MONDAY, TUESDAY, WEDNESDAY)

    (trade,) = result.trades
    # Bought at 100 plus 10 bps = 100.10. (1000 - 1) / 100.10 = 9 shares: 900.90 + 1 = 901.90.
    # Sold at 102 less 10 bps = 101.898: 917.082 - 1 = 916.082. The gain is 14.182.
    assert trade.entry_price == Decimal("100.1000") and trade.quantity == 9
    assert trade.exit_price == Decimal("101.8980")
    assert trade.pnl == Decimal("14.18") and trade.return_pct == Decimal("1.57")
    assert trade.entered_at == datetime(2026, 9, 22, 13, 30, tzinfo=UTC)
    assert trade.exited_at == datetime(2026, 9, 22, 13, 45, tzinfo=UTC)
    assert trade.same_day
    assert trade.reason_in == "up 2.04% into the close of Sep 21, 2026, up 1.00% after hours"
    assert result.metrics.final_equity == Decimal("1014.18")
    assert result.metrics.total_return_pct == Decimal("1.42")
    whole = result.study.whole
    assert whole.avg_gross_pct == Decimal("2.000")
    assert whole.avg_net_pct == Decimal("1.572")  # 14.182 / 901.90
    assert whole.avg_cost_pct == Decimal("0.428")
    assert counts(result) == {
        "No session just before it to read": 1,
        "Both up: bought": 1,
        "Did not agree: did nothing": 1,
    }


def test_buy_and_hold_starts_at_the_first_open_the_rule_could_have_bought():
    result = run(UP_MONDAY, TUESDAY, WEDNESDAY)
    # 9 shares at 100.10 plus 1 leaves 98.10; Wednesday closes at 100: 998.10, a loss of 0.19%.
    assert result.metrics.benchmark_return_pct == Decimal("-0.19")


def test_the_signal_reads_nothing_from_930_on():
    """Change everything from 9:30 on Tuesday and the decision to buy is the same decision."""
    crash = session(TUE, 90, 80, close=50, pre=101)
    trade = run(UP_MONDAY, crash, WEDNESDAY).trades[0]
    assert trade.reason_in == run(UP_MONDAY, TUESDAY, WEDNESDAY).trades[0].reason_in
    assert trade.entry_price == Decimal("90.0900")


def test_both_down_does_nothing_and_never_shorts():
    down = session(MON, 102, close=100)
    result = run(down, session(TUE, 99, 90, pre=99), session(WED, 90, pre=90))
    assert result.trades == []
    assert counts(result)["Both down: did nothing"] == 1
    assert result.metrics.final_equity == Decimal("1000.00")


@pytest.mark.parametrize(
    "monday, before_open",
    [
        (session(MON, 98, close=100), 99),  # up, then down
        (session(MON, 102, close=100), 101),  # down, then up
        (session(MON, 98, close=100), 100),  # up, then nowhere: not agreement
        (session(MON, 100, 99, close=100), 101),  # nowhere, then up
    ],
)
def test_disagreeing_does_nothing(monday, before_open):
    result = run(monday, session(TUE, 100, 102, pre=before_open), session(WED, 102))
    assert result.trades == []
    assert counts(result)["Did not agree: did nothing"] == 1


def test_no_extended_hours_trade_is_no_signal_and_not_a_flat_night():
    result = run(UP_MONDAY, session(TUE, 100, 102), session(WED, 102, pre=103))
    # Tuesday has nothing from Monday's close to 9:30. Wednesday agrees: 100 to 102, then 103.
    assert counts(result)["Nothing traded after hours, so no signal"] == 1
    assert [t.entered_at.day for t in result.trades] == [23]


def test_evening_trades_count_when_nothing_traded_before_the_open():
    monday = session(MON, 98, close=100, evening=101)
    assert len(run(monday, session(TUE, 100, 102), WEDNESDAY).trades) == 1


def test_the_after_hours_readings_can_differ():
    """Up in the evening, down again by the morning."""
    monday = session(MON, 98, close=100, evening=101)
    days = (monday, session(TUE, 100, 102, pre=99), session(WED, 102))
    assert run(*days).trades == []
    evening = run(*days, params={"after_hours": Decimal(2)})
    assert len(evening.trades) == 1
    assert "that evening only" in evening.study.rule
    # The evening reading has no evening on Tuesday, and does not borrow the morning.
    assert counts(evening)["Nothing traded after hours, so no signal"] == 1


def test_the_close_readings_can_differ():
    """Up over the session, down over the last hour: 98 at the open, 104 at 3:00, 100 at 4:00."""
    monday = session(MON, 98, at_3pm=104, close=100)
    days = (monday, session(TUE, 100, 102, pre=101), session(WED, 101, pre=101))
    assert len(run(*days).trades) == 1
    last_hour = run(*days, params={"close_reading": Decimal(2)})
    assert last_hour.trades == []
    assert "last hour" in last_hour.study.rule


def test_every_reading_is_shown_beside_the_one_chosen():
    result = run(UP_MONDAY, TUESDAY, WEDNESDAY)
    assert [r.label for r in result.study.readings] == [
        "Whole session, through the next morning",
        "Whole session, that evening only",
        "Last hour, through the next morning",
        "Last hour, that evening only",
    ]
    # Nothing traded in the evening on any day; the last hour of Monday rose from 98 to 100.
    assert [r.trades for r in result.study.readings] == [1, 0, 1, 0]


def test_930_is_930_on_both_sides_of_a_daylight_saving_change():
    """The clocks change on Nov 1, 2026: 9:30 am is 13:30 UTC on Friday and 14:30 on Monday."""
    friday, monday, tuesday = date(2026, 10, 30), date(2026, 11, 2), date(2026, 11, 3)
    result = run(
        session(friday, 98, close=100),
        session(monday, 100, 102, pre=101),
        session(tuesday, 102, 103, pre=103),
        start=friday,
        end=tuesday,
    )
    assert [t.entered_at.hour for t in result.trades] == [14, 14]
    assert [t.exited_at.minute for t in result.trades] == [45, 45]
    earlier = run(UP_MONDAY, TUESDAY, WEDNESDAY).trades[0]
    assert earlier.entered_at.hour == 13


def test_a_half_day_closes_at_one():
    """The day after Thanksgiving. 1:00 pm is the close, noon starts the last hour, and what
    trades at 2:00 pm is after hours."""
    wednesday, friday, monday = date(2026, 11, 25), date(2026, 11, 27), date(2026, 11, 30)
    half = session(friday, 98, at_3pm=104, close=100, evening=101, ends="13:00")
    days = (session(wednesday, 98), half, session(monday, 100, 102))
    dates = {"start": wednesday, "end": monday}
    result = run(*days, **dates)
    assert [t.entered_at.day for t in result.trades] == [30]
    assert "up 2.04% into the close of Nov 27, 2026, up 1.00%" in result.trades[0].reason_in
    # From noon it fell, 104 to 100, so the last-hour reading does not agree.
    assert run(*days, **dates, params={"close_reading": Decimal(2)}).trades == []
    assert any("1 half day in this period" in line for line in result.study.handling)


def test_no_930_bar_means_no_trade_and_a_missing_945_bar_fills_at_the_next_open():
    late_start = [b for b in TUESDAY if b.ts.hour != 13 or b.ts.minute != 30]
    result = run(UP_MONDAY, late_start, WEDNESDAY)
    assert result.trades == []
    assert counts(result)["Both up, but it could not be bought at 9:30 am"] == 1
    # And with no 9:30 price there is no whole-session direction for the next day to use.
    assert counts(result)["A price was missing the day before, so no signal"] == 1

    halted = [b for b in TUESDAY if b.ts.minute != 45 or b.ts.hour != 13]
    trade = run(UP_MONDAY, halted, WEDNESDAY).trades[0]
    assert trade.exited_at == datetime(2026, 9, 22, 14, 0, tzinfo=UTC)


def test_a_day_that_stops_trading_early_has_no_close_to_read():
    stopped = [b for b in UP_MONDAY if b.ts.hour < 18]  # nothing from 2:00 pm New York time
    result = run(stopped, TUESDAY, WEDNESDAY)
    assert result.trades == []
    assert counts(result)["A price was missing the day before, so no signal"] == 1


def test_a_hole_of_days_is_not_a_night():
    later = MON + timedelta(days=8)
    result = run(
        UP_MONDAY,
        session(later, 100, 102, pre=101),
        session(later + timedelta(days=1), 102),
        end=later + timedelta(days=1),
    )
    assert result.trades == []
    assert counts(result)["No session just before it to read"] == 2


def test_a_missed_split_is_named_and_not_hidden():
    result = run(UP_MONDAY, session(TUE, 50, 51, pre=50), session(WED, 51))
    assert any(
        "1 overnight move bigger than 15% (Sep 22, 2026)" in w and "Nothing was left out" in w
        for w in result.warnings
    )
    assert not any("bigger than 15%" in w for w in run(UP_MONDAY, TUESDAY, WEDNESDAY).warnings)


# --- against the same trade every morning ---------------------------------------------------------


def test_the_every_day_baseline_by_hand():
    whole = run(UP_MONDAY, TUESDAY, WEDNESDAY).study.whole
    # Tuesday 100 to 102 is up 2%. Wednesday 101 to 100 is down 0.990%. The average is 0.505%.
    assert whole.every_day_trades == 2
    assert whole.every_day_avg_gross_pct == Decimal("0.505")
    # Tuesday leaves 1014.182. Wednesday buys 10 at 101.101 plus 1, 1012.01, and sells at 99.90
    # less 1, 998.00. That leaves 1000.172.
    assert whole.every_day_return_pct == Decimal("0.02")


def test_signal_adds_nothing_is_said_when_it_does_not_beat_every_morning():
    """The picked morning falls and the skipped one rises."""
    result = run(UP_MONDAY, session(TUE, 100, 99, pre=101), session(WED, 100, 103, pre=98))
    said = [w for w in result.warnings if w.startswith("The signal adds nothing")]
    assert len(said) == 1
    assert "buying every morning with no signal averaged" in said[0]


def test_signal_adds_nothing_is_not_said_when_it_does():
    warnings = run(UP_MONDAY, TUESDAY, WEDNESDAY).warnings
    assert not any("adds nothing" in w for w in warnings)
    # One picked morning proves nothing, and that is said instead.
    assert any("could be chance" in w for w in warnings)


def alternating(picked: int, skipped: int, pairs: int = 30):
    """Days that swing between a morning the rule buys and one it skips, with their moves in
    tenths of a percent. The picked ones vary a little so there is a spread to measure."""
    days, day = [session(date(2026, 1, 5), 98, close=100)], date(2026, 1, 6)
    for i in range(pairs * 2):
        while day.weekday() >= 5:
            day += timedelta(days=1)
        bought = i % 2 == 0
        move = Decimal(picked if bought else skipped) / 10 + Decimal(i % 4) / 100
        # A day the rule buys closes below its open, so the next one is skipped.
        close = 99 if bought else 103
        days.append(session(day, 100, 100 + move, close=close, pre=104 if bought else 98))
        day += timedelta(days=1)
    return days, {"start": date(2026, 1, 5), "end": day}


def test_a_clear_lead_is_not_called_chance_and_an_edge_over_its_cost_is_not_doubted():
    days, dates = alternating(picked=8, skipped=-8)
    result = run(*days, **dates, initial_cash=Decimal(10000), commission_per_order=Decimal(0))
    text = " ".join(result.warnings)
    assert result.study.whole.trades == 30
    assert "could be chance" not in text
    assert "adds nothing" not in text
    assert "does not cover its cost" not in text


def test_an_edge_smaller_than_its_cost_is_said():
    days, dates = alternating(picked=1, skipped=-8)
    result = run(*days, **dates, initial_cash=Decimal(10000), commission_per_order=Decimal(0))
    # Up about 0.11% before costs, and 10 bps each way is 0.20%.
    whole = result.study.whole
    assert whole.avg_gross_pct < whole.avg_cost_pct
    assert any(
        w.startswith(
            f"The move does not cover its cost: the average trade moved {whole.avg_gross_pct}%"
        )
        for w in result.warnings
    )


# --- the report ----------------------------------------------------------------------------------


def test_years_and_the_held_out_part_add_up_to_the_whole():
    days, dates = alternating(picked=8, skipped=-8)
    earlier = session(date(2025, 12, 31), 100, close=101)
    result = run(
        session(date(2025, 12, 30), 98, close=100, evening=101),
        earlier,
        session(date(2026, 1, 2), 101, close=100),
        *days,
        start=date(2025, 12, 30),
        end=dates["end"],
        out_of_sample_fraction=Decimal("0.4"),
    )
    study = result.study
    assert [y.label for y in study.years] == ["2025", "2026"]
    assert [y.trades for y in study.years] == [1, 30]
    assert sum(y.days for y in study.years) == study.whole.days == sum(d.days for d in study.days)
    assert study.in_sample.trades + study.out_of_sample.trades == study.whole.trades
    assert study.in_sample.days == int(study.whole.days * Decimal("0.6"))
    assert result.in_sample.total_return_pct == study.in_sample.total_return_pct
    assert result.out_of_sample.benchmark_return_pct == study.out_of_sample.benchmark_return_pct


def test_the_warnings_name_the_slippage_and_trading_within_one_day():
    warnings = run(UP_MONDAY, TUESDAY, WEDNESDAY).warnings
    assert any("assumed to be 10 bps worse" in w and "The open" in w for w in warnings)
    assert any("uses intraday margin" in w for w in warnings)
    assert not any("fake" in w for w in warnings)
    assert not any("IEX" in w for w in warnings)
    fake = run_study(request(), HandBuilt(UP_MONDAY, TUESDAY, WEDNESDAY, name="fake"))
    assert fake.warnings[0].startswith("These bars are fake")


def test_prices_rounded_too_coarsely_are_doubted():
    cents = [session(d, "0.80", "0.81", pre="0.82") for d in (MON, TUE, WED)]
    # Half a cent on 80 cents is 0.625%.
    assert any("rounding alone can be 0.625% of a price" in w for w in run(*cents).warnings)
    fine = [session(d, "0.8000", "0.8101", pre="0.82") for d in (MON, TUE, WED)]
    assert not any("rounding alone" in w for w in run(*fine).warnings)


def test_a_late_listing_says_what_was_not_tested():
    result = run(UP_MONDAY, TUESDAY, WEDNESDAY, start=date(2016, 1, 4))
    assert "Prices begin on Sep 21, 2026. Nothing before that was tested." in result.warnings


def test_what_cannot_be_run_is_a_sentence():
    with pytest.raises(BacktestError, match="Only 2 trading days"):
        run(UP_MONDAY, TUESDAY)
    with pytest.raises(BacktestError, match="reads 1Min, 5Min, 15Min bars"):
        run(UP_MONDAY, TUESDAY, WEDNESDAY, timeframe="1Hour")
    with pytest.raises(BacktestError, match="runs as a backtest"):
        run(UP_MONDAY, TUESDAY, WEDNESDAY, strategy="sma_cross")


def test_a_holiday_with_stray_prints_is_not_a_session():
    stray = [bar(date(2026, 9, 7), "8:00", 500)]  # Labor Day
    friday, tuesday, wednesday = date(2026, 9, 4), date(2026, 9, 8), date(2026, 9, 9)
    result = run(
        session(friday, 98, close=100), stray, session(tuesday, 100, 102, pre=101),
        session(wednesday, 102), start=friday, end=wednesday,
    )  # fmt: skip
    assert result.study.whole.days == 3
    assert len(result.trades) == 1
