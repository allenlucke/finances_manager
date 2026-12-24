"""The second price source (D-18): daily closes for what the first one does not carry.

Every Tiingo answer here is a local stand-in. The success shape is the one its documentation
shows; the error shapes are not documented, so several plausible ones are covered.
"""

import json
import threading
from datetime import date, datetime
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, HTTPServer
from typing import ClassVar
from urllib.parse import parse_qs, urlparse

import httpx
import pytest
from fastapi.testclient import TestClient

from finances_ai.app import app
from finances_ai.market import (
    AlpacaProvider,
    FakeCloses,
    FakeProvider,
    MarketDataError,
    TiingoCloses,
    closes_with_fallback,
    quotes_with_fallback,
    second_source_from_env,
)
from finances_ai.market.provider import NEW_YORK

client = TestClient(app)

# As text, so the digits are exactly what would be on the wire.
FUND = """[
 {"date":"2026-12-22T00:00:00.000Z","close":141.07,"high":141.07,"low":141.07,"open":141.07,
  "volume":0,"adjClose":139.5512,"divCash":0.0,"splitFactor":1.0},
 {"date":"2026-12-23T00:00:00.000Z","close":141.92,"high":141.92,"low":141.92,"open":141.92,
  "volume":0,"adjClose":140.4001,"divCash":0.0,"splitFactor":1.0}
]"""


def tiingo(answer, status=200, seen=None) -> TiingoCloses:
    def handler(request: httpx.Request) -> httpx.Response:
        if seen is not None:
            seen.append(request)
        text = answer(request) if callable(answer) else answer
        return text if isinstance(text, httpx.Response) else httpx.Response(status, text=text)

    return TiingoCloses("t0ken", base_url="https://t.test", transport=httpx.MockTransport(handler))


def alpaca(*known: str, seen=None) -> AlpacaProvider:
    def handler(request: httpx.Request) -> httpx.Response:
        if seen is not None:
            seen.append(request.url.params["symbols"])
        return httpx.Response(
            200,
            json={s: {"latestTrade": {"t": "2026-12-24T15:00:00Z", "p": 10.5}} for s in known},
        )

    return AlpacaProvider("k", "s", "https://a.test", transport=httpx.MockTransport(handler))


def test_a_fund_price_is_the_unadjusted_close_labelled_with_its_day():
    seen = []
    quote = tiingo(FUND, seen=seen).latest("VFINX")

    assert quote.price == Decimal("141.92")
    assert quote.previous_close == Decimal("141.07")
    assert quote.close_date == date(2026, 12, 23)
    assert quote.as_of == datetime(2026, 12, 23, 16, 0, tzinfo=NEW_YORK)
    assert quote.source == "tiingo"
    assert len(seen) == 1, "one request gives the close and the one before it"
    assert seen[0].url.path == "/tiingo/daily/VFINX/prices"


def test_the_token_is_a_header_and_never_in_the_url():
    seen = []
    tiingo(FUND, seen=seen).latest("VFINX")

    assert seen[0].headers["Authorization"] == "Token t0ken"
    assert "t0ken" not in str(seen[0].url)


def test_a_share_class_is_written_tiingos_way():
    seen = []
    quote = tiingo(FUND, seen=seen).latest("BRK.B")

    assert seen[0].url.path == "/tiingo/daily/BRK-B/prices"
    assert quote.symbol == "BRK.B", "the caller gets back the symbol it asked about"


def test_what_is_not_a_ticker_never_reaches_the_url():
    seen = []
    assert tiingo(FUND, seen=seen).latest("../X") is None
    assert tiingo(FUND, seen=seen).latest("PLAN FUND 1") is None
    assert seen == []


def test_a_price_keeps_every_digit_it_was_sent_with():
    body = '[{"date":"2026-12-23T00:00:00.000Z","close":0.12345678901234567890}]'
    assert tiingo(body).latest("VFINX").price == Decimal("0.12345678901234567890")


def test_no_move_is_claimed_across_a_split():
    quote = tiingo(FUND.replace('"splitFactor":1.0}\n]', '"splitFactor":2.0}\n]')).latest("VFINX")
    assert quote.price == Decimal("141.92")
    assert quote.previous_close is None


@pytest.mark.parametrize(
    ("status", "body"),
    [(404, '{"detail":"Not found."}'), (200, "[]"), (200, '{"detail":"Not found."}')],
)
def test_an_unknown_ticker_is_not_carried(status, body):
    assert tiingo(body, status).latest("NOPEX") is None


@pytest.mark.parametrize(
    ("status", "body", "sentence"),
    [
        (429, "", "request limit"),
        (200, '{"detail":"You have run over your hourly request allocation."}', "request limit"),
        (401, "", "refused the token in TIINGO_API_TOKEN"),
        (403, "", "refused the token"),
        (500, "", "answered 500"),
        (200, "<html>", "not a price list"),
        (200, '{"surprise":1}', "not a price list"),
        (200, '[{"date":"2026-12-23","close":null}]', "could not be read"),
        (200, '[{"date":"2026-12-23","close":0}]', "could not be read"),
        (200, '[{"date":"2026-12-23","close":true}]', "could not be read"),
        (200, '[{"date":"2026-12-23","close":NaN}]', "not a price list"),
        (200, '[{"date":"soon","close":1.5}]', "could not be read"),
        (200, "[7]", "could not be read"),
    ],
)
def test_refusals_and_nonsense_are_sentences_and_never_a_no(status, body, sentence):
    with pytest.raises(MarketDataError, match=sentence):
        tiingo(body, status).latest("VFINX")


def test_the_second_source_is_not_asked_for_what_the_first_has():
    seen = []
    quotes, warnings, not_carried = quotes_with_fallback(
        alpaca("AAPL"), tiingo(FUND, seen=seen), ["AAPL"], ["AAPL"]
    )
    assert [(q.symbol, q.source, q.close_date) for q in quotes] == [("AAPL", "alpaca", None)]
    assert (seen, warnings, not_carried) == ([], [], [])


def test_the_second_source_is_asked_once_for_what_the_first_lacks():
    seen = []
    quotes, warnings, not_carried = quotes_with_fallback(
        alpaca("AAPL"), tiingo(FUND, seen=seen), ["AAPL", "VFINX"], ["AAPL", "VFINX"]
    )
    assert [(q.symbol, q.source) for q in quotes] == [("AAPL", "alpaca"), ("VFINX", "tiingo")]
    assert len(seen) == 1
    assert (warnings, not_carried) == ([], [])


def test_the_second_source_is_not_asked_unless_the_caller_allows_it():
    """How the API backs a symbol off: it stops allowing it."""
    seen = []
    quotes, warnings, not_carried = quotes_with_fallback(
        alpaca(), tiingo(FUND, seen=seen), ["VFINX"], []
    )
    assert (quotes, seen, not_carried) == ([], [], [])
    assert warnings == ["VFINX: no quote from Alpaca (unknown symbol, or no trades yet)"]


def test_a_symbol_neither_has_is_reported_so_the_caller_can_stop_asking():
    quotes, warnings, not_carried = quotes_with_fallback(
        alpaca(), tiingo("", 404), ["PLANTRUST"], ["PLANTRUST"]
    )
    assert quotes == []
    assert not_carried == ["PLANTRUST"]
    assert warnings == ["PLANTRUST: no price source carries this"]


def test_a_spent_limit_stops_the_asking_and_keeps_what_the_first_source_gave():
    seen = []
    quotes, warnings, not_carried = quotes_with_fallback(
        alpaca("AAPL"),
        tiingo("", 429, seen=seen),
        ["AAPL", "VFINX", "FXAIX"],
        ["VFINX", "FXAIX"],
    )
    assert [q.symbol for q in quotes] == ["AAPL"]
    assert len(seen) == 1, "the next one would be refused too"
    assert not_carried == [], "a refusal is not a no"
    assert warnings == [
        "Tiingo's request limit is used up for now, so 2 symbols will be asked again later"
    ]


def test_one_unreadable_answer_does_not_stop_the_next_symbol():
    def answer(request):
        return "<html>" if "VFINX" in request.url.path else FUND

    quotes, warnings, not_carried = quotes_with_fallback(
        alpaca(), tiingo(answer), ["VFINX", "FXAIX"], ["VFINX", "FXAIX"]
    )
    assert [q.symbol for q in quotes] == ["FXAIX"]
    assert warnings == ["VFINX: Tiingo answered something that is not a price list"]
    assert not_carried == []


def test_a_slow_second_source_leaves_the_rest_for_later(monkeypatch):
    from finances_ai.market import closes

    ticks = iter([0.0, 1.0, 11.0])
    monkeypatch.setattr(closes.clock, "monotonic", lambda: next(ticks))
    quotes, warnings, not_carried = quotes_with_fallback(
        alpaca(), tiingo(FUND), ["VFINX", "FXAIX"], ["VFINX", "FXAIX"]
    )
    assert [q.symbol for q in quotes] == ["VFINX"]
    assert warnings == ["Tiingo was slow, so FXAIX will be asked later"]
    assert not_carried == []


class StrictAlpaca(BaseHTTPRequestHandler):
    """Alpaca as seen live: one symbol it calls invalid and the answer is a 400 for all of them."""

    invalid: ClassVar[set[str]] = {"MG7282", "MG7283"}
    known: ClassVar[set[str]] = {"AAPL", "VTI"}
    names_it = True
    asked: ClassVar[list[list[str]]] = []

    def do_GET(self):
        symbols = parse_qs(urlparse(self.path).query)["symbols"][0].split(",")
        self.asked.append(symbols)
        bad = next((s for s in symbols if s in self.invalid), None)
        if bad:
            message = f"invalid symbol: {bad}" if self.names_it else "bad request"
            status, body = 400, {"message": f"code=400, message={message}"}
        else:
            status = 200
            body = {s: {"latestTrade": {"p": 10.5}} for s in symbols if s in self.known}
        payload = json.dumps(body).encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *_):
        pass


@pytest.fixture
def strict_alpaca():
    handler = type("Handler", (StrictAlpaca,), {"asked": []})
    server = HTTPServer(("127.0.0.1", 0), handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    yield AlpacaProvider("k", "s", f"http://127.0.0.1:{server.server_port}"), handler
    server.shutdown()
    server.server_close()


HELD = ["AAPL", "MG7282", "VFINX", "MG7283", "VTI"]


def test_an_invalid_symbol_is_dropped_and_the_rest_are_priced(strict_alpaca):
    provider, server = strict_alpaca
    quotes, warnings = provider.quotes(HELD)

    assert [q.symbol for q in quotes] == ["AAPL", "VTI"]
    # The two invalid ones, and the fund that came back absent.
    assert [w.split(":")[0] for w in warnings] == ["MG7282", "VFINX", "MG7283"]
    assert server.asked == [
        HELD,
        ["AAPL", "VFINX", "MG7283", "VTI"],
        ["AAPL", "VFINX", "VTI"],
    ]


def test_only_invalid_symbols_is_no_prices_and_no_error(strict_alpaca):
    provider, _ = strict_alpaca
    quotes, warnings = provider.quotes(["MG7282", "MG7283"])
    assert quotes == []
    assert len(warnings) == 2


def test_a_400_that_names_nothing_is_asked_one_symbol_at_a_time_once(strict_alpaca):
    provider, server = strict_alpaca
    server.names_it = False
    quotes, _ = provider.quotes(HELD)
    assert [q.symbol for q in quotes] == ["AAPL", "VTI"]
    assert server.asked == [HELD, *[[s] for s in HELD]]


def test_dropped_and_absent_symbols_go_to_the_second_source(strict_alpaca):
    provider, _ = strict_alpaca

    def answer(request):
        return FUND if "VFINX" in request.url.path else httpx.Response(404)

    quotes, _, not_carried = quotes_with_fallback(provider, tiingo(answer), HELD, HELD)
    assert [(q.symbol, q.source) for q in quotes] == [
        ("AAPL", "alpaca"),
        ("VTI", "alpaca"),
        ("VFINX", "tiingo"),
    ]
    assert not_carried == ["MG7282", "MG7283"]


def test_with_no_second_source_the_first_ones_no_is_the_answer(strict_alpaca):
    provider, _ = strict_alpaca
    quotes, warnings, not_carried = quotes_with_fallback(provider, None, HELD, HELD)
    assert [q.symbol for q in quotes] == ["AAPL", "VTI"]
    assert not_carried == ["MG7282", "VFINX", "MG7283"]
    assert "MG7282: no price source carries this" in warnings


def test_a_400_for_every_symbol_is_a_refusal_and_not_a_no():
    provider = AlpacaProvider(
        "k",
        "s",
        "https://a.test",
        transport=httpx.MockTransport(lambda _: httpx.Response(400, json={"message": "bad feed"})),
    )
    with pytest.raises(MarketDataError, match="answered 400"):
        provider.quotes(["AAPL", "VTI"])


def test_a_slow_alpaca_is_a_refusal_and_not_a_no(strict_alpaca, monkeypatch):
    provider, _ = strict_alpaca
    ticks = iter([0.0, 0.0, 9.0])
    monkeypatch.setattr("finances_ai.market.provider.monotonic", lambda: next(ticks))
    with pytest.raises(MarketDataError, match="took too long"):
        provider.quotes(HELD)


def test_daily_closes_from_tiingo_for_a_range():
    seen = []
    empty = AlpacaProvider(
        "k",
        "s",
        "https://a.test",
        transport=httpx.MockTransport(lambda _: httpx.Response(200, json={"bars": None})),
    )
    source, closes = closes_with_fallback(
        empty, tiingo(FUND, seen=seen), "VFINX", date(2026, 12, 22), date(2026, 12, 23)
    )
    assert source == "tiingo"
    assert [(c.date.isoformat(), c.close) for c in closes] == [
        ("2026-12-22", Decimal("141.07")),
        ("2026-12-23", Decimal("141.92")),
    ]
    assert dict(seen[0].url.params) == {"startDate": "2026-12-22", "endDate": "2026-12-23"}


def test_daily_closes_nobody_has_are_an_empty_list_with_no_source():
    day = date(2026, 12, 21)
    assert closes_with_fallback(FakeProvider(), None, "FXAIX", day, day) == (None, [])
    assert closes_with_fallback(FakeProvider(), FakeCloses(), "PLANTRUST", day, day) == (None, [])
    assert closes_with_fallback(FakeProvider(), FakeCloses(), "FXAIX", day, day)[0] == "fake"


def test_daily_closes_from_alpaca_are_raw_and_dated_in_new_york():
    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request.url.params)
        bar = {"t": "2026-12-23T05:00:00Z", "o": 1, "h": 2, "l": 1, "c": 1.5, "v": 9}
        return httpx.Response(200, json={"bars": [bar], "next_page_token": None})

    provider = AlpacaProvider("k", "s", "https://a.test", transport=httpx.MockTransport(handler))
    never = tiingo(lambda _: pytest.fail("the first source had it"))
    source, closes = closes_with_fallback(
        provider, never, "AAPL", date(2026, 12, 23), date(2026, 12, 23)
    )
    assert source == "alpaca"
    assert [(c.date.isoformat(), c.close) for c in closes] == [("2026-12-23", Decimal("1.5"))]
    assert seen[0]["adjustment"] == "raw"
    # The whole of that day in New York, not in UTC.
    assert seen[0]["start"] == "2026-12-23T05:00:00Z"
    assert seen[0]["end"].startswith("2026-12-24T04:59:59")


def test_the_closes_endpoint_sends_decimal_strings(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    params = {"symbol": "aapl", "start": "2026-12-21", "end": "2026-12-23"}
    body = client.get("/market/closes", params=params).json()

    assert body["symbol"] == "AAPL"
    assert body["source"] == "fake"
    assert [c["date"] for c in body["closes"]] == ["2026-12-21", "2026-12-22", "2026-12-23"]
    assert all(isinstance(c["close"], str) for c in body["closes"])
    backwards = client.get("/market/closes", params={**params, "end": "2026-12-01"})
    assert backwards.status_code == 422
    assert client.get("/market/closes", params={**params, "symbol": "../x"}).status_code == 422


def test_the_source_is_chosen_by_the_token_and_a_fake_stack_never_calls_a_vendor():
    assert second_source_from_env({}) is None
    assert second_source_from_env({"TIINGO_API_TOKEN": "  "}) is None
    assert second_source_from_env({"TIINGO_API_TOKEN": "t"}).name == "tiingo"
    fake = {"MARKET_DATA_PROVIDER": "fake", "TIINGO_API_TOKEN": "t"}
    assert isinstance(second_source_from_env(fake), FakeCloses)


def test_the_status_says_where_funds_are_priced_or_what_would_price_them(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "alpaca")
    monkeypatch.setenv("ALPACA_API_KEY", "k")
    monkeypatch.setenv("ALPACA_API_SECRET", "s")
    monkeypatch.delenv("TIINGO_API_TOKEN", raising=False)
    off = client.get("/market/status").json()
    assert off["available"] is True
    assert off["fund_source"] is None
    assert "Set TIINGO_API_TOKEN" in off["fund_source_detail"]

    monkeypatch.setenv("TIINGO_API_TOKEN", "s3cret")
    on = client.get("/market/status")
    assert on.json()["fund_source"] == "tiingo"
    assert on.json()["fund_source_detail"] == (
        "Mutual funds are priced by Tiingo, once a day at the close."
    )
    assert "s3cret" not in on.text

    monkeypatch.setenv("MARKET_DATA_PROVIDER", "none")
    waiting = client.get("/market/status").json()["fund_source_detail"]
    assert "used once MARKET_DATA_PROVIDER is on" in waiting


def test_the_fake_stack_walks_the_whole_path(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    everything = "AAPL,FXAIX,PLANTRUST"
    body = client.get("/market/quotes", params={"symbols": everything, "second": everything}).json()

    aapl, fund = body["quotes"]
    assert aapl["close_date"] is None
    assert (fund["symbol"], fund["price"], fund["source"]) == ("FXAIX", "201.44", "fake")
    assert date.fromisoformat(fund["close_date"]) < datetime.now(NEW_YORK).date()
    assert body["second_source"] == "fake"
    assert body["not_carried"] == ["PLANTRUST"]
