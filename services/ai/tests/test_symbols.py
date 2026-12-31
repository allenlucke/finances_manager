"""What a source says about one symbol besides its price (D-18).

Every vendor answer here is a local stand-in, in the shape its documentation shows. None was recorded
from a live answer, and the live vendor is never asked.
"""

from datetime import date, timedelta
from decimal import Decimal

import httpx
import pytest
from fastapi.testclient import TestClient

from finances_ai.app import app
from finances_ai.market import TiingoCloses
from finances_ai.market.profile import (
    AlpacaProfile,
    symbol_about,
    symbol_actions,
    symbol_dividends,
    symbol_news,
)

client = TestClient(app)

# From https://docs.alpaca.markets/reference/get-v2-assets-symbol_or_asset_id
ASSET = """{"id":"b0b6dd9d-8b9b-48a9-ba46-b9d54906e415","class":"us_equity","exchange":"NASDAQ",
 "symbol":"AAPL","name":"Apple Inc. Common Stock","status":"active","tradable":true,
 "marginable":true,"shortable":true,"borrow_status":"easy_to_borrow","fractionable":true,
 "attributes":[]}"""
# From https://docs.alpaca.markets/reference/corporateactions-1
ACTIONS = """{"corporate_actions":{
 "cash_dividends":[
  {"cusip":"319829107","ex_date":"2026-05-04","foreign":false,"id":"1","payable_date":"2026-05-19",
   "process_date":"2026-05-19","rate":0.125,"record_date":"2026-05-05","special":false,
   "symbol":"FCF"},
  {"cusip":"319829107","ex_date":"2026-08-04","foreign":false,"id":"2","process_date":"2026-08-19",
   "rate":1,"special":true,"symbol":"FCF"}],
 "forward_splits":[{"cusip":"319829107","ex_date":"2025-06-10","id":"3","new_rate":10,"old_rate":1,
   "process_date":"2025-06-10","symbol":"FCF"}],
 "reverse_splits":[{"ex_date":"2024-01-02","id":"4","new_cusip":"b","new_rate":1,"old_cusip":"a",
   "old_rate":20,"process_date":"2024-01-02","symbol":"FCF"}]},
 "next_page_token":null}"""
# From https://docs.alpaca.markets/reference/news-3
NEWS = """{"news":[
 {"id":1,"headline":"Older words","author":"","created_at":"2026-12-20T15:02:10Z",
  "updated_at":"2026-12-24T15:02:10Z","summary":"Not shown","content":"","images":[],
  "symbols":["AAPL"],"source":"example wire","url":"https://news.example/older"},
 {"id":2,"headline":"Newer words","author":"","created_at":"2026-12-23T15:02:10Z",
  "updated_at":"2026-12-23T15:02:10Z","summary":"","content":"","images":[],"symbols":["AAPL"],
  "source":"example wire","url":"javascript:alert(1)"},
 {"id":3,"headline":"","created_at":"2026-12-23T15:02:10Z","source":"example wire","url":null}],
 "next_page_token":"abc"}"""
FUND = """{"ticker":"VFINX","name":"Example 500 Index Fund","exchangeCode":"NMFQS",
 "description":"Follows the 500.","startDate":"1987-03-27","endDate":"2026-12-23"}"""
FUND_ROWS = """[
 {"date":"2026-09-28T00:00:00.000Z","close":141.07,"divCash":0.0,"splitFactor":1.0},
 {"date":"2026-09-29T00:00:00.000Z","close":140.92,"divCash":0.4132,"splitFactor":1.0}]"""
SINCE = date(2016, 1, 4)
NO_FUND = '{"detail":"Not found."}'


def transport(text, status, seen):
    def handler(request: httpx.Request) -> httpx.Response:
        if seen is not None:
            seen.append(request)
        if isinstance(text, Exception):
            raise text
        return httpx.Response(status, text=text)

    return httpx.MockTransport(handler)


def alpaca(text, status=200, seen=None) -> AlpacaProfile:
    return AlpacaProfile(
        "k", "s", "https://data.test", "https://trade.test", transport(text, status, seen)
    )


def tiingo(text, status=200, seen=None) -> TiingoCloses:
    return TiingoCloses("t0ken", "https://t.test", transport(text, status, seen))


def test_asset_details_are_read_and_the_request_carries_only_the_symbol():
    seen = []
    about = symbol_about(alpaca(ASSET, seen=seen), None, "AAPL", False)

    assert about.outcome == "found"
    assert (about.name, about.exchange) == ("Apple Inc. Common Stock", "NASDAQ")
    assert (about.asset_class, about.status) == ("us_equity", "active")
    assert about.tradable is True
    assert about.fractionable is True
    assert str(seen[0].url) == "https://trade.test/v2/assets/AAPL"


def test_a_crypto_pairs_slash_does_not_become_a_folder():
    seen = []
    body = ASSET.replace("AAPL", "BTC/USD")
    assert symbol_about(alpaca(body, seen=seen), None, "BTC/USD", False).outcome == "found"
    assert seen[0].url.raw_path == b"/v2/assets/BTC%2FUSD"


def test_a_fund_is_described_by_the_second_source_and_says_so():
    seen = []
    about = symbol_about(alpaca("{}", 404), tiingo(FUND, seen=seen), "VFINX", True)

    assert (about.outcome, about.source, about.second_asked) == ("found", "tiingo", True)
    assert about.name == "Example 500 Index Fund"
    assert about.priced_from == date(1987, 3, 27)
    # It did not say, which is not a no.
    assert about.tradable is None
    assert seen[0].url.path == "/tiingo/daily/VFINX"
    assert "t0ken" not in str(seen[0].url)


def test_no_and_could_not_ask_are_kept_apart_for_what_a_symbol_is():
    nobody = symbol_about(alpaca("{}", 404), tiingo(NO_FUND, 404), "NOPE", True)
    alone = symbol_about(alpaca("{}", 404), None, "NOPE", True)
    spare = symbol_about(alpaca("{}", 404), tiingo(FUND), "VFINX", False)
    stopped = symbol_about(alpaca("{}", 404), tiingo("", 429), "VFINX", True)
    refused = symbol_about(alpaca("{}", 403), tiingo(FUND), "AAPL", True)

    assert (nobody.outcome, nobody.second_asked) == ("not_carried", True)
    assert (alone.outcome, alone.second_asked) == ("not_carried", False)
    assert (spare.outcome, spare.second_asked) == ("could_not_ask", False)
    assert "no requests to spare" in spare.detail
    assert (stopped.outcome, stopped.second_asked) == ("could_not_ask", True)
    assert "request limit" in stopped.detail
    # The first source's trouble says nothing about the symbol, so nobody else is asked.
    assert (refused.outcome, refused.second_asked) == ("could_not_ask", False)
    assert "refused the API key" in refused.detail


def test_dividends_and_splits_are_newest_first_and_exact():
    seen = []
    actions = symbol_actions(alpaca(ACTIONS, seen=seen), None, "FCF", False)

    assert actions.outcome == "found"
    assert [d.ex_date for d in actions.dividends] == [date(2026, 8, 4), date(2026, 5, 4)]
    assert actions.dividends[1].amount == Decimal("0.125")
    assert actions.dividends[1].payable_date == date(2026, 5, 19)
    assert actions.dividends[0].special is True
    assert actions.dividends[0].payable_date is None
    assert [(s.new_shares, s.old_shares) for s in actions.splits] == [(10, 1), (1, 20)]
    asked = seen[0].url.params
    assert seen[0].url.path == "/v1/corporate-actions"
    assert asked["symbols"] == "FCF"
    # Both default to today, which would find nothing on most days.
    assert date.fromisoformat(asked["end"]) - date.fromisoformat(asked["start"]) > timedelta(1800)
    # A dividend still to come is processed on the day it is paid, weeks after its ex-date.
    assert date.fromisoformat(asked["end"]) > date.today() + timedelta(60)


def test_a_source_that_refuses_a_day_to_come_is_asked_up_to_today():
    asked = []

    def handler(request: httpx.Request) -> httpx.Response:
        asked.append(date.fromisoformat(request.url.params["end"]))
        if len(asked) == 1:
            return httpx.Response(400, text='{"message":"invalid end"}')
        return httpx.Response(200, text=ACTIONS)

    profile = AlpacaProfile(
        "k", "s", "https://data.test", "https://trade.test", httpx.MockTransport(handler)
    )
    assert symbol_actions(profile, None, "FCF", False).outcome == "found"
    assert asked[0] - asked[1] == timedelta(90)


def test_a_share_that_paid_nothing_does_not_cost_the_second_source_a_request():
    seen = []
    empty = '{"corporate_actions":{},"next_page_token":null}'
    actions = symbol_actions(alpaca(empty), tiingo(FUND_ROWS, seen=seen), "ZZTEST", False)

    assert (actions.outcome, actions.second_asked) == ("nothing_in_range", False)
    assert seen == []


def test_a_funds_payouts_come_from_the_second_sources_price_rows():
    empty = '{"corporate_actions":{},"next_page_token":null}'
    actions = symbol_actions(alpaca(empty), tiingo(FUND_ROWS), "VFINX", True)

    assert (actions.outcome, actions.source, actions.second_asked) == ("found", "tiingo", True)
    assert [(d.ex_date, d.amount) for d in actions.dividends] == [
        (date(2026, 9, 29), Decimal("0.4132"))
    ]
    assert actions.splits == []


@pytest.mark.parametrize(
    ("status", "body", "outcome"),
    [
        (403, '{"message":"forbidden"}', "not_in_plan"),
        (400, '{"message":"invalid symbol: AAPL"}', "not_carried"),
        (400, '{"message":"invalid limit"}', "could_not_ask"),
        (401, "{}", "could_not_ask"),
        (429, "{}", "could_not_ask"),
        (500, "oops", "could_not_ask"),
        (200, "<html>", "could_not_ask"),
        (200, "[]", "could_not_ask"),
        (200, "{}", "could_not_ask"),
    ],
)
def test_each_kind_of_refusal_is_its_own_answer(status, body, outcome):
    news = symbol_news(alpaca(body, status), "AAPL")
    actions = symbol_actions(alpaca(body, status), None, "AAPL", False)

    assert (news.outcome, actions.outcome) == (outcome, outcome)
    assert (news.detail is not None) == (outcome == "could_not_ask")


def test_an_unreachable_vendor_is_could_not_ask_everywhere():
    down = alpaca(httpx.ConnectError("no route"))
    for answer in (
        symbol_about(down, tiingo(FUND), "AAPL", True),
        symbol_actions(down, None, "AAPL", False),
        symbol_news(down, "AAPL"),
    ):
        assert answer.outcome == "could_not_ask"
        assert "could not be reached" in answer.detail


def test_a_dividend_that_cannot_be_read_is_not_left_out_quietly():
    broken = ACTIONS.replace('"rate":0.125', '"rate":"lots"')
    actions = symbol_actions(alpaca(broken), None, "FCF", False)

    assert actions.outcome == "could_not_ask"
    assert "could not be read" in actions.detail


def test_news_is_headline_source_time_and_a_safe_link_and_nothing_else():
    seen = []
    news = symbol_news(alpaca(NEWS, seen=seen), "BTC/USD")

    assert news.outcome == "found"
    assert [a.headline for a in news.articles] == ["Newer words", "Older words"]
    assert news.articles[1].url == "https://news.example/older"
    assert news.articles[0].url is None, "only a web address may become a link"
    assert set(news.articles[0].model_dump()) == {"headline", "source", "at", "url"}
    # The documentation writes a pair without its slash here.
    assert seen[0].url.params["symbols"] == "BTCUSD"
    assert "start" in seen[0].url.params, "it defaults to today"


def test_no_news_is_not_a_failure():
    news = symbol_news(alpaca('{"news":[],"next_page_token":null}'), "AAPL")
    assert (news.outcome, news.articles, news.detail) == ("nothing_in_range", [], None)


def test_the_endpoints_with_the_fake_provider_say_fake(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    for part in ("about", "actions", "news"):
        body = client.get(f"/market/symbols/{part}", params={"symbol": "aapl"}).json()
        assert (body["symbol"], body["outcome"], body["source"]) == ("AAPL", "found", "fake"), part
    pair = client.get("/market/symbols/about", params={"symbol": "BTC/USD"}).json()
    assert pair["asset_class"] == "crypto"
    fund = client.get("/market/symbols/about", params={"symbol": "VFINX", "second": True}).json()
    assert (fund["outcome"], fund["source"], fund["second_asked"]) == ("found", "fake", True)


def test_dividends_since_a_day_ask_one_source_and_carry_only_the_symbol():
    seen, other = [], []
    paid = symbol_dividends(
        alpaca(ACTIONS, seen=seen), tiingo(FUND_ROWS, seen=other), "FCF", SINCE, False
    )

    assert (paid.outcome, paid.source, paid.second_asked) == ("found", "alpaca", False)
    assert paid.since == SINCE
    assert [d.ex_date for d in paid.dividends] == [date(2026, 8, 4), date(2026, 5, 4)]
    assert seen[0].url.params["start"] == "2016-01-04"
    assert seen[0].url.params["symbols"] == "FCF"
    assert other == [], "the second source's requests are the caller's to spend"


def test_dividends_can_be_asked_of_the_second_source_instead():
    seen = []
    paid = symbol_dividends(alpaca(ACTIONS, seen=seen), tiingo(FUND_ROWS), "SPY", SINCE, True)

    assert seen == [], "two lists are never put together"
    assert (paid.outcome, paid.source, paid.second_asked) == ("found", "tiingo", True)
    assert [(d.ex_date, d.amount) for d in paid.dividends] == [
        (date(2026, 9, 29), Decimal("0.4132"))
    ]


@pytest.mark.parametrize(
    ("second", "outcome", "asked"),
    [
        (None, "could_not_ask", False),
        (tiingo("{}", 429), "could_not_ask", True),
        (tiingo(NO_FUND, 404), "not_carried", True),
    ],
)
def test_a_second_source_that_has_no_list_says_which_kind_of_no(second, outcome, asked):
    paid = symbol_dividends(alpaca(ACTIONS), second, "SPY", SINCE, True)
    assert (paid.outcome, paid.second_asked, paid.dividends) == (outcome, asked, [])


def test_the_made_up_dividends_have_no_quarter_missing(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    body = client.get(
        "/market/symbols/dividends", params={"symbol": "spy", "since": "2024-01-01"}
    ).json()
    assert (body["symbol"], body["outcome"], body["source"]) == ("SPY", "found", "fake")
    days = [d["ex_date"] for d in body["dividends"]]
    assert days[-4:] == ["2024-12-20", "2024-09-20", "2024-06-21", "2024-03-15"]


def test_no_provider_is_a_503_and_nonsense_a_422(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "none")
    off = client.get("/market/symbols/news", params={"symbol": "AAPL"})
    assert off.status_code == 503
    assert "MARKET_DATA_PROVIDER" in off.json()["detail"]
    for part, bad in (("about", "../etc"), ("news", "A B"), ("actions", "BTC/USD")):
        assert client.get(f"/market/symbols/{part}", params={"symbol": bad}).status_code == 422
