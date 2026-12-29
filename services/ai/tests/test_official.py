"""A share's official close: from the consolidated feed, once the day is over, and never a guess."""

from datetime import UTC, date, datetime
from decimal import Decimal

import httpx
import pytest
from fastapi.testclient import TestClient

from finances_ai.app import app
from finances_ai.market import AlpacaProvider, FakeProvider, MarketDataError
from finances_ai.market.official import closed_day, official_closes

# Monday December 28, 2026 at 9:00 pm in New York. In UTC it is already Tuesday.
MONDAY_NIGHT = datetime(2026, 12, 29, 2, 0, tzinfo=UTC)


def bar(day: str, close: float) -> dict:
    return {"t": f"{day}T05:00:00Z", "o": close, "h": close, "l": close, "c": close, "v": 5}


BARS = {
    "AAA": [bar("2026-12-24", 100.0), bar("2026-12-28", 101.07)],
    "BBB": [bar("2026-12-23", 50.5)],
}


def alpaca(handler) -> AlpacaProvider:
    return AlpacaProvider("k", "s", "https://a.test", transport=httpx.MockTransport(handler))


def answering(raw: dict, split: dict | None = None):
    asked: list[httpx.QueryParams] = []

    def handler(request: httpx.Request) -> httpx.Response:
        assert request.url.path == "/v2/stocks/bars"
        params = request.url.params
        asked.append(params)
        rows = raw if params["adjustment"] == "raw" else (split or raw)
        wanted = params["symbols"].split(",")
        return httpx.Response(200, json={"bars": {s: rows[s] for s in wanted if s in rows}})

    return handler, asked


@pytest.mark.parametrize(
    ("now", "day"),
    [
        # 3:59 pm and 4:30 pm on Monday: its evening is not over, so Thursday's is the newest. The
        # 25th was Christmas.
        (datetime(2026, 12, 28, 20, 59, tzinfo=UTC), date(2026, 12, 24)),
        (datetime(2026, 12, 28, 21, 30, tzinfo=UTC), date(2026, 12, 24)),
        (MONDAY_NIGHT, date(2026, 12, 28)),
        # 8:00 am the next morning, and the Sunday before.
        (datetime(2026, 12, 29, 13, 0, tzinfo=UTC), date(2026, 12, 28)),
        (datetime(2026, 12, 27, 17, 0, tzinfo=UTC), date(2026, 12, 24)),
    ],
)
def test_the_day_whose_close_is_out(now, day):
    assert closed_day(now) == day


def test_every_share_is_asked_for_in_one_request_on_the_consolidated_feed():
    handler, asked = answering(BARS)

    found = official_closes(alpaca(handler), ["aaa", "BBB", "ZZC/USD"], MONDAY_NIGHT)

    assert [(c.symbol, c.close, c.previous_close, c.source) for c in found.closes] == [
        ("AAA", Decimal("101.07"), Decimal("100.0"), "alpaca")
    ]
    assert found.day == date(2026, 12, 28)
    # 4:00 pm in New York.
    assert found.as_of == datetime(2026, 12, 28, 21, 0, tzinfo=UTC)
    # Two requests whatever the number of symbols, and a coin is in neither.
    assert [p["symbols"] for p in asked] == ["AAA,BBB", "AAA,BBB"]
    assert [p["adjustment"] for p in asked] == ["raw", "split"]
    assert {p["feed"] for p in asked} == {"sip"}
    # Over 15 minutes ago, which is what the free plan answers for.
    assert {p["end"] for p in asked} == {"2026-12-29T01:00:00Z"}


def test_a_share_with_no_bar_that_day_is_a_warning_and_never_an_older_close():
    handler, _ = answering(BARS)
    found = official_closes(alpaca(handler), ["BBB"], MONDAY_NIGHT)
    assert found.closes == []
    assert found.warnings == [
        "BBB: no official close for Dec 28, 2026 yet, so its last trade is shown"
    ]


def test_a_half_day_closes_at_one():
    handler, _ = answering({"AAA": [bar("2026-12-23", 99.0), bar("2026-12-24", 100.0)]})
    found = official_closes(alpaca(handler), ["AAA"], datetime(2026, 12, 26, 15, 0, tzinfo=UTC))
    assert found.as_of == datetime(2026, 12, 24, 18, 0, tzinfo=UTC)
    assert found.closes[0].previous_close == Decimal("99.0")


def test_no_move_is_claimed_across_a_split():
    raw = {"AAA": [bar("2026-12-24", 1000.0), bar("2026-12-28", 101.0)]}
    split = {"AAA": [bar("2026-12-24", 100.0), bar("2026-12-28", 101.0)]}
    handler, _ = answering(raw, split)
    [close] = official_closes(alpaca(handler), ["AAA"], MONDAY_NIGHT).closes
    assert (close.close, close.previous_close) == (Decimal("101.0"), None)


def test_an_invalid_symbol_does_not_cost_the_others_their_close():
    handler, _ = answering(BARS)

    def strict(request: httpx.Request) -> httpx.Response:
        if "XQ1001" in request.url.params["symbols"]:
            return httpx.Response(400, json={"message": "invalid symbol: XQ1001"})
        return handler(request)

    found = official_closes(alpaca(strict), ["AAA", "XQ1001"], MONDAY_NIGHT)
    assert [c.symbol for c in found.closes] == ["AAA"]


@pytest.mark.parametrize(
    "response",
    [
        httpx.Response(403, json={"message": "subscription does not permit"}),
        httpx.Response(429),
        httpx.Response(500),
        httpx.Response(200, json=[]),
        httpx.Response(200, text="<html>"),
        httpx.Response(200, json={"bars": BARS, "next_page_token": "more"}),
    ],
)
def test_could_not_ask_is_an_error_and_never_a_no(response):
    with pytest.raises(MarketDataError, match="Alpaca answered"):
        official_closes(alpaca(lambda _: response), ["AAA"], MONDAY_NIGHT)


def test_the_fake_provider_says_fake_and_agrees_with_its_own_daily_closes():
    found = official_closes(FakeProvider(), ["AAPL", "ZZC/USD"], MONDAY_NIGHT)
    [close] = found.closes
    [thursday, monday] = FakeProvider().closes("AAPL", date(2026, 12, 24), date(2026, 12, 28))
    assert (close.source, close.close, close.previous_close) == (
        "fake",
        monday.close,
        thursday.close,
    )


def test_the_endpoint_serves_it_and_the_quotes_say_which_day_is_out(monkeypatch):
    client = TestClient(app)
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    quotes = client.get("/market/quotes", params={"symbols": "AAPL"}).json()
    found = client.get("/market/official-closes", params={"symbols": "AAPL,MSFT"}).json()
    assert quotes["closed_day"] == found["day"] == closed_day().isoformat()
    assert [c["symbol"] for c in found["closes"]] == ["AAPL", "MSFT"]
    # The quote itself is still the trade: what an alert reads has not changed.
    assert quotes["quotes"][0]["close_date"] is None
    assert client.get("/market/official-closes", params={"symbols": " "}).status_code == 422


def test_the_endpoint_says_why_it_could_not_ask(monkeypatch):
    def refuse(*_):
        raise MarketDataError("Alpaca answered 503 for the official closes")

    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    monkeypatch.setattr("finances_ai.app.official_closes", refuse)
    response = TestClient(app).get("/market/official-closes", params={"symbols": "AAPL"})
    assert response.status_code == 502
    assert "503" in response.json()["detail"]
