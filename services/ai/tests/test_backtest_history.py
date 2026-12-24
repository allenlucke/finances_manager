"""What an ordinary backtest reads, what it says about it, and why it refuses (D-19)."""

import json
import threading
from datetime import UTC, date, datetime
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlparse

import httpx
import pytest
from fastapi.testclient import TestClient

from finances_ai.app import app
from finances_ai.market import AlpacaProvider, FakeProvider, MarketDataError, backtest_bars
from finances_ai.market.history import SECONDS_PER_BACKTEST, AlpacaHistory
from finances_ai.market.trading_days import trading_days

client = TestClient(app)
# The morning of Christmas Eve in New York, a trading day.
NOW = datetime(2026, 12, 24, 15, 0, tzinfo=UTC)
BODY = {
    "strategy": "sma_cross",
    "symbol": "T",
    "timeframe": "1Day",
    "start": "2026-01-05",
    "end": "2026-09-25",
}


def raw(stamp, price=10.0, **other):
    return {"t": stamp, "o": price, "h": price, "l": price, "c": price, "v": 5, **other}


def read(rows, timeframe="1Day", start=date(2026, 12, 1), end=date(2026, 12, 23), feed="iex"):
    seen = []

    def answer(request):
        seen.append(dict(request.url.params))
        return httpx.Response(200, json={"bars": rows, "next_page_token": None})

    provider = AlpacaProvider("k", "s", feed=feed, transport=httpx.MockTransport(answer))
    history = AlpacaHistory(provider, now=lambda: NOW, seconds=SECONDS_PER_BACKTEST)
    return backtest_bars(provider, "ZZTEST", timeframe, start, end, history), seen


def test_a_backtest_reads_the_consolidated_feed_with_dividends_on_both_sides():
    found, seen = read([raw("2026-12-01T05:00:00Z"), raw("2026-12-23T05:00:00Z")])
    assert (seen[0]["feed"], seen[0]["adjustment"]) == ("sip", "all")
    notes = " ".join(found.notes)
    assert "dividends are counted for the strategy and for buy and hold alike" in notes
    assert "the smaller IEX feed" in notes
    # Whole at both ends, so nothing is said about either.
    assert "Prices begin" not in notes and "Prices end" not in notes and "today" not in notes
    on_sip, _ = read([raw("2026-12-01T05:00:00Z")], feed="sip")
    assert "smaller" not in " ".join(on_sip.notes)


def test_live_bars_stay_on_the_configured_feed():
    seen = []

    def answer(request):
        seen.append(request.url.params["feed"])
        return httpx.Response(200, json={"bars": []})

    provider = AlpacaProvider("k", "s", transport=httpx.MockTransport(answer))
    provider.bars("ZZTEST", "1Day", NOW, NOW)
    assert seen == ["iex"]


def test_a_backtest_up_to_today_never_asks_for_today_and_says_so():
    rows = [raw("2026-12-01T05:00:00Z"), raw("2026-12-23T05:00:00Z")]
    found, seen = read(rows, end=date(2026, 12, 24))
    assert seen[0]["end"] == "2026-12-24T01:00:00Z"  # 8:00 pm New York on the 23rd
    assert "Prices end on Dec 23, 2026. Nothing after that was tested." in found.notes
    assert any("today is left out" in n for n in found.notes)


def test_a_short_history_is_named_and_a_weekend_is_not_a_gap():
    found, _ = read([raw("2026-12-08T05:00:00Z"), raw("2026-12-18T05:00:00Z")])
    assert found.notes[:2] == [
        "Prices begin on Dec 8, 2026. Nothing before that was tested.",
        "Prices end on Dec 18, 2026. Nothing after that was tested.",
    ]
    # Saturday to Sunday around one whole week.
    week, _ = read(
        [raw("2026-12-07T05:00:00Z"), raw("2026-12-11T05:00:00Z")],
        start=date(2026, 12, 5),
        end=date(2026, 12, 13),
    )
    assert not [n for n in week.notes if n.startswith("Prices begin") or "Prices end" in n]


def test_only_the_regular_session_is_used_within_a_day():
    clock = ["13:00", "14:00", "14:30", "20:00", "20:45", "21:00", "23:00"]
    rows = [raw(f"2026-12-23T{at}:00Z") for at in clock]
    quarter, _ = read(rows, "15Min")
    assert [f"{b.ts:%H:%M}" for b in quarter.bars] == ["14:30", "20:00", "20:45"]
    assert "Only bars from regular trading hours are used." in quarter.notes
    # The hour from 9:00 am in New York is the one that holds the open.
    hourly, _ = read(rows, "1Hour")
    assert f"{hourly.bars[0].ts:%H:%M}" == "14:00"
    daily, _ = read([raw("2026-12-23T05:00:00Z")])
    assert len(daily.bars) == 1 and not any("regular" in n for n in daily.notes)


@pytest.mark.parametrize("bad", [0, -1, None, "NaN"])
def test_a_bar_without_a_usable_price_is_left_out_and_counted(bad):
    found, _ = read([raw("2026-12-01T05:00:00Z", o=bad), raw("2026-12-02T05:00:00Z")])
    assert len(found.bars) == 1
    assert "1 bar had no usable price and was left out." in found.notes
    whole, _ = read([raw("2026-12-01T05:00:00Z")])
    assert not any("usable" in n for n in whole.notes)


def test_a_backtest_gives_up_before_the_api_stops_listening():
    at, slept = [0.0], []

    def sleep(seconds):
        slept.append(seconds)
        at[0] += seconds

    provider = AlpacaProvider(
        "k", "s", transport=httpx.MockTransport(lambda _: httpx.Response(429))
    )
    history = AlpacaHistory(
        provider,
        sleep=sleep,
        elapsed=lambda: at[0],
        now=lambda: NOW,
        seconds=SECONDS_PER_BACKTEST,
        advice="Ask for longer bars",
    )
    with pytest.raises(MarketDataError, match="longer than 85 seconds.*Ask for longer bars"):
        backtest_bars(provider, "ZZTEST", "1Day", date(2026, 1, 5), date(2026, 9, 25), history)
    assert sum(slept) <= SECONDS_PER_BACKTEST


class Vendor(BaseHTTPRequestHandler):
    """An Alpaca over real HTTP: a price every trading day, with a zero open on one of them."""

    def do_GET(self):
        asked = parse_qs(urlparse(self.path).query)
        start = datetime.fromisoformat(asked["start"][0]).date()
        end = datetime.fromisoformat(asked["end"][0]).date()
        rows = [
            raw(f"{day}T05:00:00Z", 20 + i % 7) for i, day in enumerate(trading_days(start, end))
        ]
        rows[40]["o"] = 0
        payload = json.dumps({"bars": rows, "next_page_token": None}).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *_):
        pass


def test_a_zero_in_one_bar_no_longer_fails_the_whole_backtest(monkeypatch):
    server = HTTPServer(("127.0.0.1", 0), Vendor)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "alpaca")
    monkeypatch.setenv("ALPACA_API_KEY", "k")
    monkeypatch.setenv("ALPACA_API_SECRET", "s")
    monkeypatch.setenv("ALPACA_DATA_URL", f"http://127.0.0.1:{server.server_port}")
    try:
        ran = client.post("/backtests", json=BODY)
    finally:
        server.shutdown()
        server.server_close()
    assert ran.status_code == 200, ran.text
    warnings = " ".join(ran.json()["warnings"])
    assert "1 bar had no usable price" in warnings
    assert "dividends are counted" in warnings


def test_a_one_letter_symbol_is_a_symbol(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    ran = client.post("/backtests", json=BODY)
    assert ran.status_code == 200, ran.text
    assert not any("dividends" in w for w in ran.json()["warnings"])


@pytest.mark.parametrize(
    ("change", "sentence"),
    [
        ({"symbol": "ZZC/USD"}, "The symbol is not a US ticker. Only stocks and funds"),
        ({"timeframe": "1D"}, "Bars must be 1Min, 5Min, 15Min, 1Hour or 1Day."),
        ({"params": {"fast": "x"}}, "fast must be a number."),
        ({"slippage_bps": "501"}, "Slippage must be a number from 0 to 500 bps."),
        ({"out_of_sample_fraction": "1"}, "The part held out must be 0 or more and less than 1."),
        ({"strategy": ""}, "strategy: String should have at least 1 character."),
    ],
)
def test_every_refusal_is_a_sentence(monkeypatch, change, sentence):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    for path in ("/backtests", "/studies"):
        refused = client.post(path, json={**BODY, **change})
        assert refused.status_code == 422
        assert refused.json()["detail"].startswith(sentence)


def test_an_upload_that_does_not_fit_keeps_its_list():
    """The API gives those a fixed sentence, because a list can quote the file."""
    assert isinstance(client.post("/parse/csv").json()["detail"], list)


def test_too_few_bars_counts_in_words(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    one = client.post("/backtests", json={**BODY, "start": "2026-09-25"})
    assert one.json()["detail"].startswith("Only 1 bar for T at 1Day")


def test_the_fake_walk_is_what_it_was():
    found = backtest_bars(FakeProvider(), "AAPL", "1Day", date(2026, 1, 5), date(2026, 1, 9))
    assert (len(found.bars), found.notes) == (5, [])
    assert found.bars[0].open == Decimal("189.30")
