"""Where a study's bars come from: the sip feed a page at a time, the fake walk, the reduction,
the fixed list, and the endpoints."""

from datetime import UTC, date, datetime, time
from decimal import Decimal

import httpx
import pytest
from fastapi.testclient import TestClient

from finances_ai.app import app
from finances_ai.market import AlpacaProvider, FakeProvider, MarketDataError
from finances_ai.market.history import AlpacaHistory, FakeHistory, last_finished_day
from finances_ai.market.sessions import early_close, reduce_days
from finances_ai.market.studies import run_study
from finances_ai.market.universe import FUNDS_2016, FUNDS_2016_BEGAN, UNIVERSE, UNIVERSES
from study_days import NEW_YORK, HandBuilt, request, session

client = TestClient(app)
NOW = datetime(2026, 12, 24, 15, 0, tzinfo=UTC)


class Desk:
    """An Alpaca that answers from a script, and a clock that moves only when slept on."""

    def __init__(self, *answers):
        self.answers = list(answers)
        self.seen: list[dict] = []
        self.slept: list[float] = []
        self.at = 0.0
        provider = AlpacaProvider("k", "s", feed="iex", transport=httpx.MockTransport(self._answer))
        self.history = AlpacaHistory(
            provider, sleep=self._sleep, elapsed=lambda: self.at, now=lambda: NOW
        )

    def _answer(self, req):
        self.seen.append(dict(req.url.params))
        answer = self.answers.pop(0) if len(self.answers) > 1 else self.answers[0]
        if isinstance(answer, Exception):
            raise answer
        return answer

    def _sleep(self, seconds):
        self.slept.append(seconds)
        self.at += seconds

    def read(self, start=date(2016, 1, 4), end=date(2026, 12, 23)):
        return list(self.history.pages("SPY", "15Min", start, end))


def page(stamp, token=None):
    row = {"t": stamp, "o": 1, "h": 2, "l": 0.5, "c": 1.5, "v": 9}
    return httpx.Response(200, json={"bars": [row], "next_page_token": token})


FIRST = page("2016-01-04T14:30:00Z", "p2")
LAST = page("2016-01-05T14:30:00Z")


def test_history_asks_for_sip_and_adjusted_bars_whatever_the_live_feed_is():
    desk = Desk(FIRST, LAST)
    pages = desk.read()
    assert [len(p) for p in pages] == [1, 1]
    assert desk.seen[0]["feed"] == "sip" and desk.seen[0]["adjustment"] == "all"
    assert desk.seen[0]["start"] == "2016-01-04T05:00:00Z"
    assert desk.seen[0]["end"] == "2026-12-24T01:00:00Z"  # 8:00 pm New York on the 23rd
    assert desk.seen[1]["page_token"] == "p2"
    assert desk.history.requests == 2


def test_pages_are_handed_over_before_the_next_is_asked_for():
    desk = Desk(FIRST, LAST)
    pages = desk.history.pages("SPY", "15Min", date(2016, 1, 4), date(2026, 12, 23))
    next(pages)
    assert len(desk.seen) == 1


def test_a_day_still_under_way_is_never_asked_for():
    assert last_finished_day(datetime(2026, 12, 24, 15, 0, tzinfo=UTC)) == date(2026, 12, 23)
    assert last_finished_day(datetime(2026, 12, 25, 1, 20, tzinfo=UTC)) == date(2026, 12, 24)
    desk = Desk(LAST)
    desk.read(end=date(2027, 6, 1))
    assert desk.seen[0]["end"] == "2026-12-24T01:00:00Z"
    assert Desk(LAST).read(start=date(2026, 12, 24)) == []


def test_a_rate_limit_is_waited_out_until_it_resets():
    reset = {"X-RateLimit-Reset": str(int(NOW.timestamp()) + 20)}
    desk = Desk(httpx.Response(429, headers=reset), httpx.Response(429), FIRST, LAST)
    assert len(desk.read()) == 2
    assert desk.slept == [20.0, 15.0]


def test_a_page_that_fails_is_tried_again_and_then_says_how_far_it_got():
    desk = Desk(FIRST, httpx.Response(503), httpx.ConnectError("no"), LAST)
    assert len(desk.read()) == 2

    broken = Desk(FIRST, httpx.Response(503))
    with pytest.raises(MarketDataError) as refused:
        broken.read()
    assert str(refused.value) == (
        "Alpaca answered 503, 4 times running after reading as far as Jan 4, 2016"
    )


def test_a_refusal_is_not_retried_and_keeps_the_vendors_reason():
    reason = "subscription does not permit querying recent SIP data"
    desk = Desk(httpx.Response(403, json={"message": reason}))
    with pytest.raises(MarketDataError, match=f"403 .{reason}. before any bars came"):
        desk.read()
    assert len(desk.seen) == 1


def test_a_study_that_takes_too_long_stops_itself_with_a_sentence():
    desk = Desk(FIRST, httpx.Response(429))
    with pytest.raises(
        MarketDataError, match="longer than 8 minutes.*as far as Jan 4, 2016.*fewer"
    ):
        desk.read()


def test_a_vendor_that_repeats_a_page_does_not_loop_for_ever():
    with pytest.raises(MarketDataError, match="same page"):
        Desk(FIRST).read()


# --- the fake walk, and the reduction -------------------------------------------------------------


def fake_days(timeframe, spacing, start=date(2026, 11, 23), end=date(2026, 12, 4)):
    pages = FakeHistory(FakeProvider()).pages("AAPL", timeframe, start, end)
    return list(reduce_days(pages, spacing))


def test_fake_minutes_run_from_four_to_eight_and_repeat():
    def bars(day):
        (found,) = FakeHistory(FakeProvider()).pages("AAPL", "1Min", day, day)
        return found

    full = bars(date(2026, 11, 25))
    assert len(full) == 960 and full == bars(date(2026, 11, 25))
    clocks = [b.ts.astimezone(NEW_YORK).time() for b in full]
    assert clocks[0] == time(4, 0) and clocks[-1] == time(19, 59)
    assert all(b.low <= min(b.open, b.close) and b.high >= max(b.open, b.close) for b in full)
    assert len(bars(date(2026, 11, 27))) == 780  # a half day's evening ends at 5:00 pm


def test_quarter_hour_bars_give_the_prices_minute_bars_do():
    """What makes 15Min the bar to ask for: every price either rule reads is the same."""
    by_minute, by_quarter = fake_days("1Min", 1), fake_days("15Min", 15)
    assert len(by_minute) == 10
    for one, other in zip(by_minute, by_quarter, strict=True):
        ignore = {"bars": 0}
        assert {**vars(one), **ignore} == {**vars(other), **ignore}


def test_the_early_closes_of_ten_years():
    days = {
        date.fromordinal(n)
        for n in range(date(2016, 1, 1).toordinal(), date(2027, 1, 1).toordinal())
        if early_close(date.fromordinal(n))
    }
    written = (
        "2016-11-25 2017-07-03 2017-11-24 2018-07-03 2018-11-23 2018-12-24 2019-07-03 2019-11-29 "
        "2019-12-24 2020-11-27 2020-12-24 2021-11-26 2022-11-25 2023-07-03 2023-11-24 2024-07-03 "
        "2024-11-29 2024-12-24 2025-07-03 2025-11-28 2025-12-24 2026-11-27 2026-12-24"
    )
    assert days == {date.fromisoformat(d) for d in written.split()}


@pytest.mark.parametrize("kind", ["close_overnight_agree", "ibs_dip", "dip_in_uptrend"])
def test_a_long_fake_study_adds_up(kind):
    req = request(
        kind,
        symbol="AAPL",
        start=date(2024, 1, 2),
        end=date(2026, 11, 30),
        initial_cash=Decimal(10000),
        out_of_sample_fraction=Decimal("0.3"),
    )
    result = run_study(req, FakeHistory(FakeProvider()))
    study = result.study
    assert result.warnings[0].startswith("These bars are fake")
    assert study.whole.trades > 50
    assert sum(y.trades for y in study.years) == study.whole.trades
    assert sum(d.days for d in study.days) == study.whole.days
    assert study.in_sample.trades + study.out_of_sample.trades == study.whole.trades
    assert study.whole.avg_cost_pct >= Decimal("0.2")  # 10 bps each way, and the commission
    assert result.equity_curve[-1].equity == result.metrics.final_equity
    assert len(result.equity_curve) <= 502 and len(result.trades) <= 100


# --- the list and the endpoints -------------------------------------------------------------------


def test_the_universe_is_fifty_different_symbols_with_its_story():
    assert len(UNIVERSE.symbols) == len(set(UNIVERSE.symbols)) == 50
    body = client.get("/studies/universes").json()[0]
    assert body["key"] == "traded_2026" and body["holds"] is None
    assert body["chosen_on"] == "2026-12-24" and body["symbols"][0] == "SPY"
    assert "before either strategy had been run" in body["how"]
    assert "lasted and grew" in body["caution"]


def test_the_funds_are_fixed_by_a_rule_that_reads_nothing_after_2015():
    assert FUNDS_2016.symbols == [
        *("XLB", "XLE", "XLF", "XLI", "XLK", "XLP", "XLU", "XLV", "XLY"),
        *("SPY", "QQQ", "IWM", "DIA", "EFA", "EEM", "TLT", "IEF", "LQD", "HYG", "GLD", "VNQ"),
    ]
    assert max(FUNDS_2016_BEGAN.values()) == 2007
    body = client.get("/studies/universes").json()[1]
    assert (body["key"], body["holds"], body["by_rule"]) == ("funds_2016", "funds", True)
    assert "Chosen by a rule and not by how they did" in body["how"]
    assert "XLRE and XLC are left out" in body["how"]
    assert "it is not zero" in body["caution"]
    # A portfolio is kept under SPY and shown beside it, so every list needs it.
    assert all("SPY" in u.symbols for u in UNIVERSES)
    assert len({u.key for u in UNIVERSES}) == len(UNIVERSES)


BODY = {
    "strategy": "close_overnight_agree",
    "symbol": "AAPL",
    "timeframe": "15Min",
    "start": "2026-09-01",
    "end": "2026-10-30",
}


def test_the_study_endpoint(monkeypatch):
    monkeypatch.delenv("MARKET_DATA_PROVIDER", raising=False)
    assert client.post("/studies", json=BODY).status_code == 503

    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    ran = client.post("/studies", json=BODY)
    assert ran.status_code == 200, ran.text
    assert ran.json()["study"]["whole"]["every_day_trades"] > 0
    assert isinstance(ran.json()["study"]["whole"]["avg_cost_pct"], str)
    hourly = client.post("/studies", json={**BODY, "timeframe": "1Hour"})
    assert hourly.status_code == 422 and "15Min" in hourly.json()["detail"]
    unknown = client.post("/studies", json={**BODY, "params": {"after_hours": "3"}})
    assert unknown.status_code == 422 and "at most 2" in unknown.json()["detail"]


def test_a_study_is_refused_as_a_backtest_and_live(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    ran = client.post("/backtests", json=BODY)
    live = client.post(
        "/strategies/evaluate",
        json={"strategy": "ibs_dip", "symbol": "AAPL", "timeframe": "15Min"},
    )
    assert ran.status_code == 422 and "Start it as a study" in ran.json()["detail"]
    assert live.status_code == 422 and "cannot run live" in live.json()["detail"]


def test_the_catalog_offers_the_readings_in_words():
    catalog = {c["kind"]: c for c in client.get("/strategies").json()}
    choice = catalog["close_overnight_agree"]["params"][0]
    assert catalog["close_overnight_agree"]["study"] and not catalog["sma_cross"]["study"]
    assert choice["type"] == "choice" and choice["default"] == "1"
    assert [o["value"] for o in choice["options"]] == ["1", "2"]
    assert choice["options"][1]["label"].startswith("Last hour")


def test_an_empty_answer_names_the_symbol():
    from finances_ai.market import BacktestError

    with pytest.raises(BacktestError, match="Only 0 trading days of bars for SPY"):
        run_study(request(), HandBuilt([]))
    assert session(date(2026, 9, 21), 1)[0].ts.tzinfo is not None


def test_a_study_of_one_symbol_says_which_list_it_was_for(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    asked = {**BODY, "symbol": "XLB"}
    plain = client.post("/studies", json=asked).json()
    assert "universe" not in plain["params"] and plain["study"]["universe"] is None
    listed = client.post("/studies", json={**asked, "universe": "funds_2016"}).json()
    assert listed["params"] == {**plain["params"], "universe": "funds_2016"}
    assert listed["study"]["universe"] == "funds_2016"
    assert listed["study"]["whole"] == plain["study"]["whole"]
    assert FUNDS_2016.caution in listed["warnings"]
    assert FUNDS_2016.caution in listed["study"]["cautions"]
    default = client.post("/studies", json={**asked, "universe": "traded_2026"}).json()
    assert default["params"] == plain["params"]

    absent = client.post("/studies", json={**BODY, "universe": "funds_2016"})
    assert absent.status_code == 422
    assert absent.json()["detail"] == "AAPL is not on the list funds_2016."
    unknown = client.post("/studies", json={**BODY, "universe": "winners"})
    assert unknown.status_code == 422
    assert "The lists are traded_2026, funds_2016." in unknown.json()["detail"]
