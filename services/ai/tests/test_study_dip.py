"""Buy the dip by internal bar strength (D-19), on days whose answer was worked out by hand."""

from datetime import UTC, date, datetime, time, timedelta
from decimal import Decimal

import pytest

from finances_ai.market import BacktestError, StrategyError
from finances_ai.market.studies import run_study
from study_days import MON, TUE, WED, HandBuilt, bar, request


def day_with(day, low, high, at_345, fill, close, *, ends="16:00", missing=()):
    """A session that touches ``low`` and ``high`` early, stands at ``at_345`` fifteen minutes
    before the end, trades next at ``fill``, and ends at ``close``."""
    end = datetime.combine(day, time(*map(int, ends.split(":"))))
    at = datetime.combine(day, time(9, 30))
    out = []
    while at < end:
        clock = f"{at:%H:%M}"
        if at == end - timedelta(minutes=15):
            out.append(bar(day, clock, fill, close))
        elif at.time() == time(9, 30):
            out.append(bar(day, clock, at_345, at_345, high=high, low=low))
        else:
            out.append(bar(day, clock, at_345))
        at += timedelta(minutes=15)
    return [b for b, clock in zip(out, _clocks(ends), strict=True) if clock not in missing]


def _clocks(ends):
    at, end = datetime(2026, 1, 1, 9, 30), datetime(2026, 1, 1, *map(int, ends.split(":")))
    out = []
    while at < end:
        out.append(f"{at:%H:%M}")
        at += timedelta(minutes=15)
    return out


def run(*days, **overrides):
    return run_study(request("ibs_dip", **overrides), HandBuilt(*days))


def counts(result) -> dict[str, int]:
    return {d.label: d.days for d in result.study.days}


# Range 90 to 110. At 3:45 Monday stands at 93: (93 - 90) / 20 = 0.15, below 0.2. It then trades
# at 94 and closes at 91. Tuesday stands at 100 (0.5) at 3:45, trades at 98 and closes at 99.
DIP = day_with(MON, 90, 110, 93, 94, 91)
MIDDLE = day_with(TUE, 90, 110, 100, 98, 99)
AFTER = day_with(WED, 90, 110, 100, 100, 100)


def test_the_signal_is_read_at_345_and_both_fills_are_the_next_bars_open():
    result = run(DIP, MIDDLE, AFTER)

    (trade,) = result.trades
    # Bought at 94 plus 10 bps = 94.094: 999 / 94.094 is 10 shares, 940.94 + 1 = 941.94.
    # Sold at 98 less 10 bps = 97.902: 979.02 - 1 = 978.02. The gain is 36.08.
    assert trade.entry_price == Decimal("94.0940") and trade.quantity == 10
    assert trade.exit_price == Decimal("97.9020")
    assert trade.pnl == Decimal("36.08")
    assert trade.entered_at == datetime(2026, 9, 21, 19, 45, tzinfo=UTC)  # 3:45 pm New York
    assert trade.exited_at == datetime(2026, 9, 22, 19, 45, tzinfo=UTC)
    assert trade.reason_in == "internal bar strength 0.15"
    assert trade.reason_out == "held one day"
    assert not trade.same_day and result.metrics.day_trades == 0
    assert result.metrics.final_equity == Decimal("1036.08")
    assert result.study.whole.avg_gross_pct == Decimal("4.255")  # 98 / 94 - 1
    # Overnight it is marked at Monday's 91 close: 58.06 + 910 = 968.06, a 3.19% drawdown.
    assert result.metrics.max_drawdown_pct == Decimal("3.19")
    # Buy and hold buys the same 94 and ends at 100: 58.06 + 1000 = 1058.06.
    assert result.metrics.benchmark_return_pct == Decimal("5.81")


def test_the_last_fifteen_minutes_cannot_change_the_signal():
    """A new low after 3:45 is not known at 3:45. By the close this day's strength is 0.93."""
    late_plunge = day_with(MON, 90, 110, 93, 94, 40)
    late_rally = day_with(MON, 90, 110, 93, 94, 200)
    for monday in (late_plunge, late_rally):
        assert run(monday, MIDDLE, AFTER).trades[0].reason_in == "internal bar strength 0.15"
    # And a day that only looks weak at the close was not a signal at 3:45.
    weak_close = day_with(MON, 90, 110, 100, 100, 90)
    assert run(weak_close, MIDDLE, AFTER).trades == []


def test_the_threshold_is_a_parameter_and_below_means_below():
    exactly = day_with(MON, 90, 110, 94, 94, 94)  # 0.20
    assert run(exactly, MIDDLE, AFTER).trades == []
    assert len(run(exactly, MIDDLE, AFTER, params={"threshold": Decimal("0.21")}).trades) == 1
    assert run(DIP, MIDDLE, AFTER, params={"threshold": Decimal("0.1")}).trades == []
    assert run(DIP, MIDDLE, AFTER).params == {"threshold": Decimal("0.2")}
    with pytest.raises(StrategyError, match="at most 1"):
        run(DIP, MIDDLE, AFTER, params={"threshold": Decimal(20)})


def test_a_day_with_no_range_has_no_signal():
    flat = day_with(MON, 100, 100, 100, 100, 100)
    result = run(flat, MIDDLE, AFTER)
    assert result.trades == []
    assert counts(result)["The high was the low, so no signal"] == 1


def test_two_dips_running_are_two_trades_that_both_pay():
    second = day_with(TUE, 90, 110, 93, 95, 95)
    result = run(DIP, second, AFTER)
    first, again = result.trades
    assert first.exited_at == again.entered_at
    assert first.exit_price < 95 < again.entry_price


def test_a_dip_on_the_last_day_has_no_day_to_sell_on():
    result = run(MIDDLE_ON_MONDAY, MIDDLE, day_with(WED, 90, 110, 93, 94, 94))
    assert result.trades == []
    assert counts(result)["Below the threshold on the last day, with no next day to sell on"] == 1


MIDDLE_ON_MONDAY = day_with(MON, 90, 110, 100, 98, 99)


def test_missing_bars_are_not_a_range():
    for gone in (("09:30",), ("12:00",), ("15:30",)):
        result = run(day_with(MON, 90, 110, 93, 94, 91, missing=gone), MIDDLE, AFTER)
        assert result.trades == [], gone
        assert counts(result)["Part of the day was missing, so no signal"] == 1
    # Nothing after the signal to fill on.
    result = run(day_with(MON, 90, 110, 93, 94, 91, missing=("15:45",)), MIDDLE, AFTER)
    assert counts(result)["Below the threshold, but nothing traded after the signal"] == 1


def test_a_missed_exit_sells_at_the_next_open_and_a_signal_meanwhile_is_not_doubled():
    stopped = day_with(TUE, 90, 110, 93, 94, 94, missing=("15:45",))
    (trade,) = run(DIP, stopped, AFTER).trades
    assert trade.exited_at == datetime(2026, 9, 23, 13, 30, tzinfo=UTC)
    assert "sold at the next open" in trade.reason_out


def test_a_half_day_is_read_at_1245():
    wednesday, friday, monday = date(2026, 11, 25), date(2026, 11, 27), date(2026, 11, 30)
    result = run(
        day_with(wednesday, 90, 110, 100, 100, 100),
        day_with(friday, 90, 110, 93, 94, 94, ends="13:00"),
        day_with(monday, 90, 110, 100, 98, 98),
        start=wednesday,
        end=monday,
    )
    (trade,) = result.trades
    assert trade.entered_at == datetime(2026, 11, 27, 17, 45, tzinfo=UTC)  # 12:45 New York
    assert trade.exited_at == datetime(2026, 11, 30, 20, 45, tzinfo=UTC)  # 3:45 pm


def test_it_says_what_this_test_cannot_see_and_that_dividends_are_in_both_sides():
    result = run(DIP, MIDDLE, AFTER)
    assert any("prices here begin in 2016" in w and "cannot see" in w for w in result.warnings)
    assert any(
        "splits, dividends" in line and "buy and hold alike" in line
        for line in result.study.handling
    )
    # The overnight rule's own doubts are not said here.
    assert not any("every morning" in w or "The open is" in w for w in result.warnings)
    assert result.study.whole.every_day_trades is None
    assert result.study.readings == []


# --- only in an uptrend ---------------------------------------------------------------------------

# With a 2-day average, Tuesday's is halfway between Monday's close and Tuesday's 3:45 price of 93.
LOW_MONDAY = day_with(MON, 70, 90, 80, 80, 80)  # the average is 86.50, and 93 is above it
HIGH_MONDAY = day_with(MON, 90, 110, 100, 100, 100)  # the average is 96.50, and 93 is below it
THU = date(2026, 9, 24)
TUESDAY_DIP = day_with(TUE, 90, 110, 93, 94, 91)
LAST = [day_with(WED, 90, 110, 100, 98, 99), day_with(THU, 90, 110, 100, 100, 100)]


def uptrend(*days, average=2, **overrides):
    params = {"average": Decimal(average)}
    history = HandBuilt(*days)
    return run_study(request("dip_in_uptrend", end=THU, params=params, **overrides), history)


def test_a_dip_is_bought_only_above_the_average():
    result = uptrend(LOW_MONDAY, TUESDAY_DIP, *LAST)
    (trade,) = result.trades
    # The same fills as the plain rule: 10 at 94.094, sold at 97.902.
    assert trade.pnl == Decimal("36.08")
    assert trade.entered_at == datetime(2026, 9, 22, 19, 45, tzinfo=UTC)
    # Monday only fills the average. Hold buys Tuesday's 94 too.
    assert result.study.whole.days == 3
    assert result.metrics.benchmark_return_pct == Decimal("5.81")
    assert result.study.whole.exposure_pct == Decimal("33.33")

    below = uptrend(HIGH_MONDAY, TUESDAY_DIP, *LAST)
    assert below.trades == []
    assert counts(below)["Below the threshold, but not above the average: did not buy"] == 1


def test_the_average_is_as_it_stood_at_345_and_not_at_the_close():
    # Tuesday closes at 40. Its close is below any average with 80 in it, but 3:45 is not 4:00.
    collapse = day_with(TUE, 90, 110, 93, 94, 40)
    assert len(uptrend(LOW_MONDAY, collapse, *LAST).trades) == 1
    # And a leap to 200 after 3:45 does not put 93 above the average.
    leap = day_with(TUE, 90, 110, 93, 94, 200)
    assert uptrend(HIGH_MONDAY, leap, *LAST).trades == []


def test_the_filter_is_shown_beside_every_dip():
    result = uptrend(HIGH_MONDAY, TUESDAY_DIP, *LAST)
    only, every = result.study.readings
    assert (only.label, only.trades) == ("Only above the average", 0)
    assert (every.label, every.trades) == ("Every dip, no average", 1)
    assert any("second try" in w for w in result.warnings)
    assert "above its 2-day average" in result.study.rule


def test_too_few_days_for_the_average_is_refused_and_a_late_start_is_said():
    with pytest.raises(BacktestError, match="Only 4 trading days .* needs at least 202"):
        uptrend(LOW_MONDAY, TUESDAY_DIP, *LAST, average=200)
    warnings = uptrend(LOW_MONDAY, TUESDAY_DIP, *LAST).warnings
    assert any("needs 2 days of prices first, so the test begins on Sep 22" in w for w in warnings)
