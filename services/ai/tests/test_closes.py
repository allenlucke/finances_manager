"""The second price source (D-18): daily closes for what the first one does not carry.

Every Tiingo answer here is a local stand-in. The success shape is the one its documentation
shows; the error shapes are not documented, so several plausible ones are covered.
"""

import json
import threading
from datetime import UTC, date, datetime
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
    daily_closes,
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

    ticks = iter([0.0, 0.0, 1.0, 11.0])
    monkeypatch.setattr(closes.clock, "monotonic", lambda: next(ticks))
    quotes, warnings, not_carried = quotes_with_fallback(
        alpaca(), tiingo(FUND), ["VFINX", "FXAIX"], ["VFINX", "FXAIX"]
    )
    assert [q.symbol for q in quotes] == ["VFINX"]
    assert warnings == ["Tiingo was slow, so FXAIX will be asked later"]
    assert not_carried == []


class StrictAlpaca(BaseHTTPRequestHandler):
    """Alpaca as seen live: one symbol it calls invalid and the answer is a 400 for all of them."""

    invalid: ClassVar[set[str]] = {"XQ1001", "XQ1002"}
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


HELD = ["AAPL", "XQ1001", "VFINX", "XQ1002", "VTI"]


def test_an_invalid_symbol_is_dropped_and_the_rest_are_priced(strict_alpaca):
    provider, server = strict_alpaca
    quotes, warnings = provider.quotes(HELD)

    assert [q.symbol for q in quotes] == ["AAPL", "VTI"]
    # The two invalid ones, and the fund that came back absent.
    assert [w.split(":")[0] for w in warnings] == ["XQ1001", "VFINX", "XQ1002"]
    assert server.asked == [
        HELD,
        ["AAPL", "VFINX", "XQ1002", "VTI"],
        ["AAPL", "VFINX", "VTI"],
    ]


def test_only_invalid_symbols_is_no_prices_and_no_error(strict_alpaca):
    provider, _ = strict_alpaca
    quotes, warnings = provider.quotes(["XQ1001", "XQ1002"])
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
    assert not_carried == ["XQ1001", "XQ1002"]


def test_with_no_second_source_the_first_ones_no_is_the_answer(strict_alpaca):
    provider, _ = strict_alpaca
    quotes, warnings, not_carried = quotes_with_fallback(provider, None, HELD, HELD)
    assert [q.symbol for q in quotes] == ["AAPL", "VTI"]
    assert not_carried == ["XQ1001", "VFINX", "XQ1002"]
    assert "XQ1001: no price source carries this" in warnings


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
    answer = daily_closes(
        empty, tiingo(FUND, seen=seen), "VFINX", date(2026, 12, 22), date(2026, 12, 23)
    )
    assert (answer.source, answer.outcome, answer.second_asked) == ("tiingo", "found", True)
    assert answer.missing == []
    assert [c.split_factor for c in answer.closes] == [1, 1]
    assert [(c.date.isoformat(), c.close) for c in answer.closes] == [
        ("2026-12-22", Decimal("141.07")),
        ("2026-12-23", Decimal("141.92")),
    ]
    assert dict(seen[0].url.params) == {"startDate": "2026-12-22", "endDate": "2026-12-23"}


def test_daily_closes_nobody_has_are_an_empty_list_with_no_source():
    day = date(2026, 12, 21)
    for second, symbol, outcome in (
        (None, "FXAIX", "nothing_in_range"),
        (FakeCloses(), "PLANTRUST", "not_carried"),
    ):
        answer = daily_closes(FakeProvider(), second, symbol, day, day)
        assert (answer.source, answer.closes, answer.outcome) == (None, [], outcome)
        assert answer.missing == [day]
    assert daily_closes(FakeProvider(), FakeCloses(), "FXAIX", day, day).source == "fake"


def test_daily_closes_from_alpaca_are_raw_and_dated_in_new_york():
    seen = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append(request.url.params)
        bar = {"t": "2026-12-23T05:00:00Z", "o": 1, "h": 2, "l": 1, "c": 1.5, "v": 9}
        return httpx.Response(200, json={"bars": [bar], "next_page_token": None})

    provider = AlpacaProvider("k", "s", "https://a.test", transport=httpx.MockTransport(handler))
    never = tiingo(lambda _: pytest.fail("the first source had it"))
    answer = daily_closes(provider, never, "AAPL", date(2026, 12, 23), date(2026, 12, 23))
    assert answer.source == "alpaca"
    assert [(c.date.isoformat(), c.close) for c in answer.closes] == [
        ("2026-12-23", Decimal("1.5"))
    ]
    assert [p["adjustment"] for p in seen] == ["raw", "split"]
    # The whole of that day in New York, not in UTC.
    assert seen[0]["start"] == "2026-12-23T05:00:00Z"
    assert seen[0]["end"].startswith("2026-12-24T04:59:59")


def daily_alpaca(raw: dict[str, float], adjusted: dict[str, float] | None = None, status=200):
    """Alpaca's daily bars, stamped at midnight in New York as it does."""

    def handler(request: httpx.Request) -> httpx.Response:
        if status != 200:
            return httpx.Response(status, json={"message": "code=400, message=invalid symbol: ZZT"})
        split = request.url.params["adjustment"] == "split"
        prices = adjusted if split and adjusted is not None else raw
        bars = [
            {"t": f"{day}T05:00:00Z", "o": p, "h": p, "l": p, "c": p, "v": 1}
            for day, p in prices.items()
        ]
        return httpx.Response(200, json={"bars": bars or None})

    return AlpacaProvider("k", "s", "https://a.test", transport=httpx.MockTransport(handler))


def tiingo_days(prices: dict[str, float], split: dict[str, float] | None = None, seen=None):
    rows = [
        {"date": f"{d}T00:00:00.000Z", "close": p, "splitFactor": (split or {}).get(d, 1.0)}
        for d, p in prices.items()
    ]
    return tiingo(json.dumps(rows), seen=seen)


MON, WED = date(2026, 12, 21), date(2026, 12, 23)


def test_a_partial_answer_names_the_missing_days_and_the_second_source_fills_them():
    thin = daily_alpaca({"2026-12-21": 10.0, "2026-12-23": 12.0})

    alone = daily_closes(thin, None, "ZZT", MON, WED)
    assert (alone.outcome, alone.missing) == ("found", [date(2026, 12, 22)])

    second = tiingo_days({"2026-12-21": 10.02, "2026-12-22": 11.0, "2026-12-23": 12.02})
    filled = daily_closes(thin, second, "ZZT", MON, WED)
    # Only the hole is filled: the first source's own days stay as it gave them.
    assert [(c.close, c.source) for c in filled.closes] == [
        (Decimal("10.0"), "alpaca"),
        (Decimal("11.0"), "tiingo"),
        (Decimal("12.0"), "alpaca"),
    ]
    assert (filled.missing, filled.source, filled.second_asked) == ([], "alpaca and tiingo", True)


def test_a_whole_answer_never_costs_a_second_request():
    whole = daily_alpaca({"2026-12-21": 10.0, "2026-12-22": 11.0, "2026-12-23": 12.0})
    never = tiingo(lambda _: pytest.fail("the first source had them all"))
    answer = daily_closes(whole, never, "ZZT", MON, WED)
    assert (answer.outcome, answer.missing, answer.second_asked) == ("found", [], False)


def test_a_day_that_is_not_over_and_a_holiday_are_not_missing():
    today = datetime.now(NEW_YORK).date()
    ahead = daily_closes(daily_alpaca({}), None, "ZZT", today, today)
    assert ahead.missing == []
    christmas = daily_closes(
        daily_alpaca({"2025-12-24": 5.0, "2025-12-26": 5.0}),
        None,
        "ZZT",
        date(2025, 12, 24),
        date(2025, 12, 28),
    )
    assert christmas.missing == []


def test_could_not_ask_keeps_what_the_first_source_had():
    thin = daily_alpaca({"2026-12-21": 10.0})
    refused = daily_closes(thin, tiingo("", 429), "ZZT", MON, WED)
    assert refused.outcome == "could_not_ask"
    assert refused.second_asked is True
    assert "request limit" in refused.detail
    assert [c.close for c in refused.closes] == [Decimal("10.0")]
    assert refused.missing == [date(2026, 12, 22), WED]

    never = tiingo(lambda _: pytest.fail("the caller had no request to spare"))
    held = daily_closes(thin, never, "ZZT", MON, WED, may_ask_second=False)
    assert (held.outcome, held.second_asked) == ("could_not_ask", False)

    down = daily_closes(daily_alpaca({}, status=500), never, "ZZT", MON, WED)
    assert (down.outcome, down.detail) == ("could_not_ask", "Alpaca answered 500 for ZZT bars")


def test_not_carried_and_nothing_in_these_dates_are_two_answers():
    empty = daily_alpaca({})
    unknown = daily_alpaca({}, status=400)
    assert daily_closes(empty, tiingo("", 404), "ZZT", MON, WED).outcome == "not_carried"
    assert daily_closes(empty, tiingo("[]"), "ZZT", MON, WED).outcome == "nothing_in_range"
    assert daily_closes(empty, None, "ZZT", MON, WED).outcome == "nothing_in_range"
    assert daily_closes(unknown, None, "ZZT", MON, WED).outcome == "not_carried"


def test_a_split_is_read_from_where_alpacas_raw_and_adjusted_prices_part():
    raw = {"2026-12-21": 1208.88, "2026-12-22": 121.79, "2026-12-23": 120.91}
    adjusted = {**raw, "2026-12-21": 120.89}
    answer = daily_closes(daily_alpaca(raw, adjusted), None, "ZZT", MON, WED)
    assert [c.close for c in answer.closes] == [
        Decimal("1208.88"),
        Decimal("121.79"),
        Decimal("120.91"),
    ]
    assert [c.split_factor for c in answer.closes] == [1, 10, 1]
    # One for twenty, and a cheap share whose cents do not divide evenly.
    reverse = daily_alpaca(
        {"2026-12-21": 0.5, "2026-12-22": 10.0}, {"2026-12-21": 10.0, "2026-12-22": 10.0}
    )
    assert [c.split_factor for c in daily_closes(reverse, None, "ZZT", MON, WED).closes] == [
        1,
        Decimal("0.05"),
    ]
    cheap = daily_alpaca(
        {"2026-12-21": 1.01, "2026-12-22": 1.02}, {"2026-12-21": 1.0, "2026-12-22": 1.02}
    )
    assert [c.split_factor for c in daily_closes(cheap, None, "ZZT", MON, WED).closes] == [1, 1]


def test_the_second_sources_split_replaces_the_one_that_was_worked_out():
    """The hole is on the split day, so the two would otherwise put one split on two days."""
    thin = daily_alpaca(
        {"2026-12-21": 100.0, "2026-12-23": 10.0}, {"2026-12-21": 10.0, "2026-12-23": 10.0}
    )
    second = tiingo_days(
        {"2026-12-21": 100.0, "2026-12-22": 10.0, "2026-12-23": 10.0}, {"2026-12-22": 10.0}
    )
    answer = daily_closes(thin, second, "ZZT", MON, WED)
    assert [c.split_factor for c in answer.closes] == [1, 10, 1]


def test_a_fake_close_is_the_same_whatever_range_it_is_asked_for_in():
    days = (date(2026, 6, 1), date(2026, 6, 8), date(2026, 6, 12))
    answers = [FakeProvider().closes("ZZTEST", start, date(2026, 6, 12)) for start in days]
    assert len({a[-1].close for a in answers}) == 1
    assert answers[0][-5:] == answers[1]
    assert len({c.close for c in answers[0]}) > 1, "and it moves from day to day"
    assert FakeCloses().closes("ZZTEST", days[2], days[2]) == answers[2]

    split = FakeProvider().closes("ZZSPLIT", date(2026, 6, 9), date(2026, 6, 10))
    assert [c.split_factor for c in split] == [1, 10]
    assert 9 < split[0].close / split[1].close < 11


def test_the_days_the_market_was_open():
    from finances_ai.market.trading_days import holidays, is_trading_day, trading_days

    # The exchange's published lists.
    assert sorted(d.isoformat()[5:] for d in holidays(2026)) == [
        "01-01",
        "01-19",
        "02-16",
        "04-03",
        "05-25",
        "06-19",
        "07-03",
        "09-07",
        "11-26",
        "12-25",
    ]
    assert sorted(d.isoformat()[5:] for d in holidays(2025)) == [
        "01-01",
        "01-20",
        "02-17",
        "04-18",
        "05-26",
        "06-19",
        "07-04",
        "09-01",
        "11-27",
        "12-25",
    ]
    # New Year's Day 2022 was a Saturday, and the Friday before it was an ordinary day.
    assert is_trading_day(date(2021, 12, 31))
    assert not is_trading_day(date(2025, 1, 9))
    assert len(trading_days(date(2025, 1, 1), date(2025, 12, 31))) == 250


def test_the_closes_endpoint_says_what_kind_of_answer_it_is(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    params = {"symbol": "FXAIX", "start": "2026-12-21", "end": "2026-12-23"}
    held = client.get("/market/closes", params={**params, "second": "false"})
    assert held.status_code == 200, "what the first source had is still worth keeping"
    assert held.json()["outcome"] == "could_not_ask"
    assert client.get("/market/closes", params=params).json()["outcome"] == "found"
    trust = client.get("/market/closes", params={**params, "symbol": "PLANTRUST"}).json()
    assert (trust["outcome"], trust["closes"]) == ("not_carried", [])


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


# ---------- crypto pairs ----------


def crypto_alpaca(answer, status=200, seen=None) -> AlpacaProvider:
    def handler(request: httpx.Request) -> httpx.Response:
        if seen is not None:
            seen.append(request)
        body = answer(request) if callable(answer) else answer
        return httpx.Response(status, json=body)

    return AlpacaProvider("k", "s", "https://a.test", transport=httpx.MockTransport(handler))


def crypto_bar(stamp: str, close: float) -> dict:
    return {"t": stamp, "o": 1, "h": 9, "l": 1, "c": close, "v": 0.01, "n": 4, "vw": 2.5}


SAT, SUN = date(2026, 6, 6), date(2026, 6, 7)


def test_crypto_closes_every_day_and_says_at_what_hour():
    seen = []

    def pages(request):
        if "page_token" not in request.url.params:
            return {
                "bars": {"ZZC/USD": [crypto_bar("2026-06-06T05:00:00Z", 2.125)]},
                "next_page_token": "more",
            }
        return {
            "bars": {"ZZC/USD": [crypto_bar("2026-06-07T05:00:00Z", 2.25)]},
            "next_page_token": None,
        }

    never = tiingo(lambda _: pytest.fail("the second source has no crypto here"))
    answer = daily_closes(crypto_alpaca(pages, seen=seen), never, "ZZC/USD", SAT, SUN)

    assert (answer.outcome, answer.missing, answer.second_asked) == ("found", [], False)
    # A weekend, which is no holiday here.
    assert [(c.date, c.close) for c in answer.closes] == [
        (SAT, Decimal("2.125")),
        (SUN, Decimal("2.25")),
    ]
    # Midnight in Chicago is one in the morning in New York.
    assert answer.closes[0].closes_at == datetime(2026, 6, 7, 1, 0, tzinfo=NEW_YORK)
    assert seen[0].url.path == "/v1beta3/crypto/us/bars"
    assert dict(seen[0].url.params) == {
        "symbols": "ZZC/USD",
        "timeframe": "1Day",
        "start": "2026-06-06T00:00:00Z",
        "end": "2026-06-07T23:59:59Z",
        "limit": "10000",
        "sort": "asc",
    }
    assert seen[1].url.params["page_token"] == "more"


@pytest.mark.parametrize(
    ("stamp", "day", "ends"),
    [
        ("2026-01-05T06:00:00Z", date(2026, 1, 5), "2026-01-06T06:00:00+00:00"),  # Chicago
        ("2026-01-05T05:00:00Z", date(2026, 1, 5), "2026-01-06T05:00:00+00:00"),  # New York
        ("2026-01-05T00:00:00Z", date(2026, 1, 5), "2026-01-06T00:00:00+00:00"),  # UTC
        # The clocks go forward this day, so it is 23 hours long.
        ("2026-03-08T06:00:00Z", date(2026, 3, 8), "2026-03-09T05:00:00+00:00"),
    ],
)
def test_the_hour_a_crypto_day_ends_comes_from_the_bar_itself(stamp, day, ends):
    provider = crypto_alpaca({"bars": {"ZZC/USD": [crypto_bar(stamp, 2)]}})
    (close,) = provider.closes("ZZC/USD", day, day)
    assert close.date == day
    assert close.closes_at.astimezone(UTC).isoformat() == ends


def test_a_missing_crypto_day_is_named_and_a_day_not_over_is_left_out():
    today = datetime.now(UTC).date()
    bars = [
        crypto_bar("2026-06-06T05:00:00Z", 2),
        crypto_bar("2026-06-08T05:00:00Z", 3),
        crypto_bar(f"{today}T06:00:00Z", 4),
    ]
    provider = crypto_alpaca({"bars": {"ZZC/USD": bars}})
    assert daily_closes(provider, None, "ZZC/USD", SAT, date(2026, 6, 8)).missing == [SUN]
    assert today not in {c.date for c in provider.closes("ZZC/USD", SAT, today)}


@pytest.mark.parametrize(
    ("status", "body", "outcome"),
    [
        (200, {"bars": {}, "next_page_token": None}, "nothing_in_range"),
        (200, {"bars": None}, "nothing_in_range"),
        (400, {"message": "code=400, message=invalid symbol: ZZC/USD"}, "not_carried"),
        (400, {"message": "invalid symbol: ZZCUSD"}, "not_carried"),
        (400, {"message": "end should not be before start"}, "could_not_ask"),
        (403, {"message": "forbidden"}, "could_not_ask"),
        (429, {"message": "too many requests"}, "could_not_ask"),
        (500, {"message": "oops"}, "could_not_ask"),
        # Nothing the documentation describes, so nothing is concluded from any of them.
        (200, [], "could_not_ask"),
        (200, {"bars": [crypto_bar("2026-06-06T05:00:00Z", 2)]}, "could_not_ask"),
        (200, {"bars": {"OTHER/USD": []}}, "could_not_ask"),
        (200, {"bars": {"ZZC/USD": [{"t": "2026-06-06T05:00:00Z"}]}}, "could_not_ask"),
        (200, {"bars": {"ZZC/USD": [crypto_bar("soon", 2)]}}, "could_not_ask"),
        (200, {"bars": {"ZZC/USD": [crypto_bar("2026-06-06T05:00:00Z", 0)]}}, "could_not_ask"),
        (
            200,
            {"bars": {"ZZC/USD": [crypto_bar(f"2026-06-06T0{h}:00:00Z", 2) for h in (5, 6)]}},
            "could_not_ask",
        ),
    ],
)
def test_the_three_outcomes_hold_for_crypto(status, body, outcome):
    answer = daily_closes(crypto_alpaca(body, status), None, "ZZC/USD", SAT, SUN)
    assert answer.outcome == outcome
    assert (answer.detail is not None) == (outcome == "could_not_ask")


def test_the_closes_endpoint_takes_a_crypto_pair(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    params = {"symbol": "zzc/usd", "start": "2026-06-06", "end": "2026-06-07"}
    body = client.get("/market/closes", params=params).json()
    assert (body["symbol"], body["outcome"], len(body["closes"])) == ("ZZC/USD", "found", 2)
    assert body["closes"][0]["closes_at"] == "2026-06-07T05:00:00Z"
    share = client.get("/market/closes", params={**params, "symbol": "AAPL", "end": "2026-06-08"})
    assert share.json()["closes"][0]["closes_at"] is None
    for nonsense in ("ZZC/", "/USD", "ZZC/USD/X", "../USD"):
        assert (
            client.get("/market/closes", params={**params, "symbol": nonsense}).status_code == 422
        )


# ---------- the latest price of a crypto pair ----------


def coin(price=2.125, at="2026-12-24T14:59:58.508607832Z", before=2.0) -> dict:
    return {
        "dailyBar": {"t": "2026-12-24T06:00:00Z", "c": 9},
        "latestQuote": {"ap": 3, "bp": 1, "t": at},
        "latestTrade": {"i": 1, "p": price, "s": 0.05, "t": at, "tks": "B"},
        "prevDailyBar": {"t": "2026-12-23T06:00:00Z", "c": before},
    }


def test_a_crypto_price_is_its_latest_trade_at_the_moment_it_traded():
    seen = []

    def answer(request):
        if "crypto" in request.url.path:
            return {"snapshots": {"ZZC/USD": coin()}}
        return {"AAPL": {"latestTrade": {"p": 10.5}}}

    never = tiingo(lambda _: pytest.fail("the second source has no crypto here"))
    asked = ["AAPL", "ZZC/USD"]
    quotes, warnings, not_carried = quotes_with_fallback(
        crypto_alpaca(answer, seen=seen), never, asked, asked
    )
    assert (warnings, not_carried) == ([], [])
    price = quotes[1]
    assert (price.symbol, price.price, price.previous_close) == (
        "ZZC/USD",
        Decimal("2.125"),
        Decimal("2.0"),
    )
    assert price.as_of == datetime(2026, 12, 24, 14, 59, 58, 508607, tzinfo=UTC)
    # The day before ended when its own bar says, and a share's has no hour of its own.
    assert price.previous_close_at == datetime(2026, 12, 24, 6, tzinfo=UTC)
    assert quotes[0].previous_close_at is None
    # A moment and not a close.
    assert (price.close_date, price.source) == (None, "alpaca")
    assert [(r.url.path, r.url.params["symbols"]) for r in seen] == [
        ("/v2/stocks/snapshots", "AAPL"),
        ("/v1beta3/crypto/us/snapshots", "ZZC/USD"),
    ]


@pytest.mark.parametrize(
    ("status", "body", "carried"),
    [
        (200, {"snapshots": {}}, False),
        (400, {"message": "code=400, message=invalid symbol: ZZC/USD"}, False),
        (400, {"message": "invalid symbol: ZZCUSD"}, False),
        # Known, and nothing to read a price from.
        (200, {"snapshots": {"ZZC/USD": coin(price=0)}}, None),
        (200, {"snapshots": {"ZZC/USD": coin(at="soon")}}, None),
        (200, {"snapshots": {"ZZC/USD": {}}}, None),
        # Could not ask.
        (400, {"message": "bad request"}, None),
        (403, {"message": "forbidden"}, None),
        (429, {"message": "too many requests"}, None),
        (500, {"message": "oops"}, None),
        (200, {"snapshots": None}, None),
        (200, {"snapshots": []}, None),
        (200, [], None),
    ],
)
def test_only_a_clean_no_says_a_pair_is_not_carried(status, body, carried):
    def handler(request):
        if "crypto" not in request.url.path:
            return httpx.Response(200, json={"AAPL": {"latestTrade": {"p": 10.5}}})
        return httpx.Response(status, json=body)

    provider = AlpacaProvider("k", "s", "https://a.test", transport=httpx.MockTransport(handler))
    quotes, warnings, not_carried = quotes_with_fallback(provider, None, ["AAPL", "ZZC/USD"], [])
    # Whatever happens to the coin, the share keeps its price.
    assert [q.symbol for q in quotes] == ["AAPL"]
    assert not_carried == (["ZZC/USD"] if carried is False else [])
    assert len(warnings) == 1 and warnings[0].startswith("ZZC/USD")
    assert ("no price source carries this" in warnings[0]) == (carried is False)


def test_a_day_before_with_no_readable_hour_keeps_its_close():
    snapshot = coin()
    snapshot["prevDailyBar"]["t"] = "soon"
    provider = crypto_alpaca({"snapshots": {"ZZC/USD": snapshot}})
    (price,), _, _ = provider.crypto_quotes(["ZZC/USD"], 10)
    assert (price.previous_close, price.previous_close_at) == (Decimal("2.0"), None)


def test_one_invalid_pair_does_not_cost_the_other_its_price():
    def handler(request):
        if "ZZX/USD" in request.url.params["symbols"]:
            return httpx.Response(400, json={"message": "invalid symbol: ZZX/USD"})
        return httpx.Response(200, json={"snapshots": {"ZZC/USD": coin()}})

    provider = AlpacaProvider("k", "s", "https://a.test", transport=httpx.MockTransport(handler))
    quotes, _, absent = provider.crypto_quotes(["ZZX/USD", "ZZC/USD"], 10)
    assert ([q.symbol for q in quotes], absent) == (["ZZC/USD"], ["ZZX/USD"])


def test_no_time_left_is_not_a_no():
    provider = crypto_alpaca(lambda _: pytest.fail("asked with no time left"))
    with pytest.raises(MarketDataError, match="no time left"):
        provider.crypto_quotes(["ZZC/USD"], 0)


def test_the_quotes_endpoint_takes_a_crypto_pair(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    body = client.get("/market/quotes", params={"symbols": "zzc/usd,AAPL"}).json()
    assert {q["symbol"] for q in body["quotes"]} == {"ZZC/USD", "AAPL"}
    assert all(q["close_date"] is None for q in body["quotes"])
    ended = {q["symbol"]: q["previous_close_at"] for q in body["quotes"]}
    assert ended["ZZC/USD"] is not None and ended["AAPL"] is None
