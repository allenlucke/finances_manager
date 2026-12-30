"""One share's options after a session (M13e). Every answer comes from a server on this machine, in the
shapes the service was seen to give on December 30, 2026. Alpaca is never asked."""

import json
import threading
from datetime import UTC, date, datetime
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlsplit

import pytest
from fastapi.testclient import TestClient

from finances_ai.app import app
from finances_ai.market import options as module
from finances_ai.market.options import AlpacaOptions, Contract, options_off, parse_contract

TUESDAY = date(2026, 12, 29)
# 9:00 pm on Tuesday in New York, when it is already Wednesday in UTC.
EVENING = datetime(2026, 12, 30, 2, 0, tzinfo=UTC)
SNAPSHOTS = "/v1beta1/options/snapshots/AAPL"
CONTRACTS = "/v2/options/contracts"


def snapshot(bid=None, ask=None, volume=None, day="2026-12-29", **more):
    """One contract as the service sends it. No volume is no bar: nothing traded that day."""
    out = {"latestTrade": {"p": 74.55, "s": 1, "t": "2026-12-29T14:57:50.97Z"}, **more}
    if bid is not None:
        out["latestQuote"] = {"bp": bid, "bs": 70, "ap": ask, "as": 25, "t": f"{day}T21:00:03.517Z"}
    if volume is not None:
        out["dailyBar"] = {"c": 74.42, "o": 74.89, "n": 13, "v": volume, "t": f"{day}T05:00:00Z"}
    return out


def contract(symbol, interest, as_of="2026-12-28"):
    return {"symbol": symbol, "open_interest": interest, "open_interest_date": as_of}


# The share closed at 271. Its nearest strike is 270, listed for three days.
USUAL = {
    "AAPL270102C00270000": snapshot(3.0, 3.2, 5200, impliedVolatility=0.31),
    "AAPL270102P00270000": snapshot(1.9, 2.1, 800, impliedVolatility=0.33),
    "AAPL270102C00275000": snapshot(0.9, 1.0, 100),
    "AAPL270115C00270000": snapshot(7.0, 7.4, 400),
    "AAPL270115P00270000": snapshot(5.6, 5.8),
    "AAPL270115P00260000": snapshot(2.0, 2.2, 200),
}
OPEN = [
    contract("AAPL270102C00270000", "310"),
    contract("AAPL270102P00270000", "4000"),
    contract("AAPL270102C00275000", None),
    contract("AAPL270115C00270000", "90"),
    contract("AAPL270115P00270000", "10", "2026-12-24"),
]


class Handler(BaseHTTPRequestHandler):
    answers: dict = {}
    seen: list = []

    def do_GET(self):
        parts = urlsplit(self.path)
        params = {k: v[0] for k, v in parse_qs(parts.query).items()}
        self.seen.append((parts.path, params, dict(self.headers)))
        answer = self.answers.get(parts.path, (404, {"message": "not here"}))
        status, body = answer(params) if callable(answer) else answer
        payload = (body if isinstance(body, str) else json.dumps(body)).encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *_):
        pass


class Local:
    def __init__(self):
        self.handler = type("H", (Handler,), {"answers": {}, "seen": []})
        self.server = HTTPServer(("127.0.0.1", 0), self.handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.server.server_port}"
        self.has(USUAL, OPEN)

    def has(self, snapshots, contracts=()):
        self.answer(SNAPSHOTS, 200, {"snapshots": snapshots, "next_page_token": None})
        self.answer(CONTRACTS, 200, {"option_contracts": list(contracts), "next_page_token": None})

    def answer(self, path, status, body):
        self.handler.answers[path] = (status, body)

    def ask(self, now=EVENING, price="271", day=TUESDAY, **more):
        reader = AlpacaOptions("key", "secret", self.url, self.url, now=lambda: now, **more)
        return reader.summary("AAPL", day, Decimal(price))

    def asked(self, path):
        return [params for at, params, _ in self.handler.seen if at == path]


@pytest.fixture
def alpaca():
    local = Local()
    yield local
    local.server.shutdown()
    local.server.server_close()


# ---------- the contract's name ----------


@pytest.mark.parametrize(
    ("symbol", "is_"),
    [
        ("AAPL261230C00270000", Contract("AAPL", date(2026, 12, 30), "call", Decimal("270"))),
        ("AAPL270115P00272500", Contract("AAPL", date(2027, 1, 15), "put", Decimal("272.5"))),
        ("SPY270115P00000500", Contract("SPY", date(2027, 1, 15), "put", Decimal("0.5"))),
        ("T270115C00022000", Contract("T", date(2027, 1, 15), "call", Decimal("22"))),
        ("AAPL1270115C00022000", Contract("AAPL1", date(2027, 1, 15), "call", Decimal("22"))),
        ("AAPL", None),
        ("AAPL261330C00270000", None),
        ("AAPL261230X00270000", None),
        ("AAPL261230C0027000", None),
    ],
)
def test_a_contracts_name_says_what_it_is(symbol, is_):
    assert parse_contract(symbol) == is_


# ---------- a session, by hand ----------


def test_a_session_worked_by_hand(alpaca):
    found = alpaca.ask()

    assert (found.outcome, found.source, found.detail, found.whole) == (
        "found",
        "alpaca",
        None,
        True,
    )
    # January 2: 3.10 for the call and 2.00 for the put, 5.10 of 271 is 1.88%.
    # January 15: 7.20 and 5.70, 12.90 of 271 is 4.76%.
    assert [(e.expires_on, e.strike, e.straddle, e.move_pct) for e in found.expirations] == [
        (date(2027, 1, 2), Decimal("270"), Decimal("5.10"), Decimal("1.88")),
        (date(2027, 1, 15), Decimal("270"), Decimal("12.90"), Decimal("4.76")),
    ]
    assert found.skipped == []
    # 5200 + 100 + 400, and 800 + 200. The one with no bar did not trade.
    assert (found.call_volume, found.put_volume) == (5700, 1000)
    assert found.put_call_ratio == Decimal("0.1754")
    # 310 + 90, and 4000 + 10. The one with no figure is not a zero and not in it.
    assert (found.call_open_interest, found.put_open_interest) == (400, 4010)
    assert found.open_interest_date == date(2026, 12, 28)
    # 400 against 90 is not 500 contracts. 800 against 4000 is not five times.
    assert [(c.kind, c.strike, c.volume, c.open_interest) for c in found.large] == [
        ("call", Decimal("270"), 5200, 310)
    ]
    assert (found.implied_volatility, found.implied_volatility_expires_on) == (
        Decimal("0.31"),
        date(2027, 1, 2),
    )
    assert found.notes == []


def test_it_asks_for_the_estimated_feed_and_sends_only_a_ticker_and_dates(alpaca):
    alpaca.ask()
    dates = {
        "expiration_date_gte": "2026-12-30",
        "expiration_date_lte": "2027-02-12",
        "limit": "1000",
    }
    assert alpaca.asked(SNAPSHOTS) == [{"feed": "indicative", **dates}]
    assert alpaca.asked(CONTRACTS) == [{"underlying_symbols": "AAPL", **dates}]
    assert alpaca.handler.seen[0][2]["APCA-API-KEY-ID"] == "key"


def test_the_strike_is_the_nearest_and_the_lower_of_two_as_near(alpaca):
    legs = {
        f"AAPL270102{kind}00{strike}000": snapshot(1, 1.1, 1)
        for kind in "CP"
        for strike in (265, 270, 275)
    }
    alpaca.has(legs)
    assert alpaca.ask(price="272.50").expirations[0].strike == Decimal("270")
    assert alpaca.ask(price="272.51").expirations[0].strike == Decimal("275")


@pytest.mark.parametrize(
    ("leg", "why"),
    [
        (snapshot(0, 2.1, 5), "the 270 put has a quote on one side only"),
        (snapshot(2.1, 0, 5), "the 270 put has a quote on one side only"),
        # 0.25 of a midpoint of 1 is the most, so 0.87 to 1.13 is too wide.
        (snapshot(0.87, 1.13, 5), "the 270 put has a bid and an ask more than 25% apart"),
        (snapshot(2.2, 2.1, 5), "the 270 put has a bid above its ask"),
        (snapshot(volume=5), "the 270 put has no quote from that day"),
        (snapshot(1.9, 2.1, 5, day="2026-12-28"), "the 270 put has no quote from that day"),
        (None, "the 270 put is not listed"),
    ],
)
def test_an_expiration_that_cannot_say_is_skipped_and_says_why(alpaca, leg, why):
    has = {**USUAL, "AAPL270102P00270000": leg}
    alpaca.has({name: one for name, one in has.items() if one is not None}, OPEN)
    found = alpaca.ask()
    assert [(s.expires_on, s.why) for s in found.skipped] == [(date(2027, 1, 2), why)]
    assert [e.expires_on for e in found.expirations] == [date(2027, 1, 15)]


def test_a_quote_exactly_a_quarter_wide_is_taken(alpaca):
    alpaca.has({**USUAL, "AAPL270102P00270000": snapshot(1.75, 2.25)}, OPEN)
    assert alpaca.ask().expirations[0].straddle == Decimal("5.10")


def test_a_strike_far_from_the_price_is_not_at_the_money(alpaca):
    found = alpaca.ask(price="200")
    assert found.expirations == []
    assert {s.why for s in found.skipped} == {"it has no strike within 10% of the share's price"}
    assert found.implied_volatility is None


def test_a_bar_of_another_day_is_not_that_days_volume(alpaca):
    alpaca.has({**USUAL, "AAPL270102C00270000": {**snapshot(3.0, 3.2), **_old_bar(9000)}}, OPEN)
    found = alpaca.ask()
    assert found.call_volume == 500
    assert found.large == []


def _old_bar(volume):
    return {"dailyBar": {"v": volume, "t": "2026-12-28T05:00:00Z"}}


def test_with_no_calls_there_is_no_ratio_and_with_no_figure_no_open_interest(alpaca):
    alpaca.has({"AAPL270102P00270000": snapshot(1.9, 2.1, 7)})
    found = alpaca.ask()
    assert (found.call_volume, found.put_volume, found.put_call_ratio) == (0, 7, None)
    assert (found.call_open_interest, found.open_interest_date) == (None, None)


def test_implied_volatility_is_the_sources_or_absent(alpaca):
    without = {
        n: {k: v for k, v in s.items() if k != "impliedVolatility"} for n, s in USUAL.items()
    }
    alpaca.has(without, OPEN)
    assert alpaca.ask().implied_volatility is None
    put = {**without, "AAPL270102P00270000": USUAL["AAPL270102P00270000"]}
    alpaca.has(put, OPEN)
    assert alpaca.ask().implied_volatility == Decimal("0.33")
    # Another expiration's is not the nearest one's.
    later = {**without, "AAPL270115C00270000": snapshot(7, 7.4, 1, impliedVolatility=0.4)}
    alpaca.has(later, OPEN)
    assert alpaca.ask().implied_volatility is None


@pytest.mark.parametrize(
    ("volume", "interest", "named"),
    [
        (500, "100", True),
        (499, "0", False),
        (500, "101", False),
        (500, "0", True),
        (900, None, False),
    ],
)
def test_a_large_contract_is_500_and_five_times_what_was_open(alpaca, volume, interest, named):
    alpaca.has(
        {"AAPL270102C00270000": snapshot(3, 3.2, volume)},
        [contract("AAPL270102C00270000", interest)],
    )
    assert bool(alpaca.ask().large) is named


def test_the_five_largest_are_given_largest_first(alpaca):
    names = [f"AAPL270102C00{strike}000" for strike in range(260, 267)]
    alpaca.has(
        {name: snapshot(1, 1.1, 1000 + i) for i, name in enumerate(names)},
        [contract(name, "1") for name in names],
    )
    assert [c.volume for c in alpaca.ask().large] == [1006, 1005, 1004, 1003, 1002]


def test_a_contract_changed_by_a_merger_is_left_out_and_counted(alpaca):
    alpaca.has({**USUAL, "AAPL1270102C00270000": snapshot(9, 9.1, 7777)}, OPEN)
    found = alpaca.ask()
    assert found.call_volume == 5700
    assert found.notes == ["1 contract is left out, changed by a merger or a split of the share."]


# ---------- pages ----------


def paged(alpaca, pages):
    """The snapshots a page at a time, each naming the next. Past the last there is always more."""

    def answer(params):
        at = int(params.get("page_token", 0))
        more = str(at + 1) if at + 1 < len(pages) or len(pages) > module.MOST_PAGES else None
        return 200, {"snapshots": pages[at], "next_page_token": more}

    alpaca.handler.answers[SNAPSHOTS] = answer


def test_every_page_is_read(alpaca):
    items = list(USUAL.items())
    paged(alpaca, [dict(items[:2]), dict(items[2:5]), dict(items[5:])])
    found = alpaca.ask()
    assert [p.get("page_token") for p in alpaca.asked(SNAPSHOTS)] == [None, "1", "2"]
    assert (found.contracts, found.whole, found.call_volume) == (6, True, 5700)


def test_past_the_cap_it_stops_and_says_so(alpaca):
    items = list(USUAL.items())
    strikes = range(300, 300 + module.MOST_PAGES)
    rest = [{f"AAPL270115C00{strike}000": snapshot(1, 1.1, 1)} for strike in strikes]
    paged(alpaca, [dict(items), *rest])
    found = alpaca.ask(page=2)
    assert len(alpaca.asked(SNAPSHOTS)) == module.MOST_PAGES
    assert found.whole is False
    assert found.notes == ["Only the first 30 contracts were read, so the totals are not whole."]
    # The last expiration read may lack the strike that matters.
    assert [e.expires_on for e in found.expirations] == [date(2027, 1, 2)]
    assert [s.why for s in found.skipped] == ["not all of its contracts were read"]


def test_open_interest_past_the_cap_is_not_whole_either(alpaca):
    alpaca.answer(CONTRACTS, 200, {"option_contracts": OPEN, "next_page_token": "again"})
    found = alpaca.ask()
    assert len(alpaca.asked(CONTRACTS)) == module.MOST_PAGES
    assert found.whole is False
    assert len(found.expirations) == 2


# ---------- answers that are not figures ----------


def test_the_feed_nobody_signed_for_is_could_not_ask_in_the_services_words(alpaca):
    def answer(params):
        if params["feed"] == "opra":
            return 403, {"message": "OPRA agreement is not signed"}
        return 200, {"snapshots": USUAL}

    alpaca.handler.answers[SNAPSHOTS] = answer
    refused = alpaca.ask(feed="opra")
    assert refused.outcome == "could_not_ask"
    assert refused.detail == "Alpaca answered 403: OPRA agreement is not signed"
    assert alpaca.ask().outcome == "found"


@pytest.mark.parametrize("path", [SNAPSHOTS, CONTRACTS])
@pytest.mark.parametrize(
    ("status", "body", "says"),
    [
        (401, {}, "Alpaca refused the API key"),
        (429, {}, "Alpaca's request limit is used up for now"),
        (500, "<html>", "Alpaca answered 500"),
        (400, {"message": "bad limit"}, "Alpaca answered 400: bad limit"),
        (200, "<html>", "Alpaca answered something that could not be read"),
        (200, {"other": 1}, "Alpaca answered without a"),
    ],
)
def test_no_answer_is_could_not_ask_and_never_nothing(alpaca, path, status, body, says):
    alpaca.answer(path, status, body)
    found = alpaca.ask()
    assert found.outcome == "could_not_ask"
    assert found.detail.startswith(says)


def test_nobody_there_is_could_not_ask():
    reader = AlpacaOptions(
        "k", "s", "http://127.0.0.1:9", "http://127.0.0.1:9", now=lambda: EVENING
    )
    found = reader.summary("AAPL", TUESDAY, Decimal("271"))
    assert (found.outcome, found.detail) == (
        "could_not_ask",
        "Alpaca could not be reached (ConnectError)",
    )


def test_a_share_with_no_options_is_its_own_answer(alpaca):
    alpaca.has({})
    assert alpaca.ask().outcome == "nothing_listed"
    alpaca.answer(SNAPSHOTS, 400, {"message": "invalid symbol: AAPL"})
    assert alpaca.ask().outcome == "nothing_listed"


def test_figures_all_from_an_earlier_day_are_not_that_days(alpaca):
    alpaca.has({"AAPL270102C00270000": snapshot(3, 3.2, 10, day="2026-12-28")}, OPEN)
    found = alpaca.ask()
    assert found.outcome == "could_not_ask"
    assert found.detail == "Alpaca has no option figures from Dec 29, 2026 yet"


@pytest.mark.parametrize(
    ("now", "day", "asks"),
    [
        (EVENING, TUESDAY, True),
        # Its evening is not over; then Wednesday at 9:29 and at 9:30 in the morning.
        (datetime(2026, 12, 29, 22, 0, tzinfo=UTC), TUESDAY, False),
        (datetime(2026, 12, 30, 14, 29, tzinfo=UTC), TUESDAY, True),
        (datetime(2026, 12, 30, 14, 30, tzinfo=UTC), TUESDAY, False),
        # Noon on Christmas, a Friday, for the day before it.
        (datetime(2026, 12, 25, 17, 0, tzinfo=UTC), date(2026, 12, 24), True),
    ],
)
def test_a_session_can_be_read_until_the_next_one_opens(alpaca, now, day, asks):
    found = alpaca.ask(now=now, day=day)
    assert bool(alpaca.handler.seen) is asks
    if not asks:
        assert found.outcome == "could_not_ask"
        assert found.detail == "Alpaca's option figures are not those of Dec 29, 2026 now"


# ---------- the address ----------


def test_with_no_keys_it_is_off_and_nothing_is_sent(alpaca, monkeypatch):
    monkeypatch.setenv("ALPACA_DATA_URL", alpaca.url)
    monkeypatch.setenv("ALPACA_ASSETS_URL", alpaca.url)
    monkeypatch.setenv("ALPACA_API_KEY", "")
    monkeypatch.setenv("ALPACA_API_SECRET", "")
    client = TestClient(app)
    ask = {"symbol": "aapl", "day": "2026-12-29", "price": "271"}

    for provider, says in (("none", "MARKET_DATA"), ("fake", "stand-in"), ("alpaca", "API_KEY")):
        monkeypatch.setenv("MARKET_DATA_PROVIDER", provider)
        refused = client.get("/market/symbols/options", params=ask)
        assert refused.status_code == 503
        assert says in refused.json()["detail"]
        assert client.get("/market/status").json()["options_off"] == refused.json()["detail"]
    assert alpaca.handler.seen == []

    monkeypatch.setenv("ALPACA_API_KEY", "key")
    monkeypatch.setenv("ALPACA_API_SECRET", "secret")
    monkeypatch.setattr(module.AlpacaOptions, "_still_that_day", lambda self, day: None)
    answer = client.get("/market/symbols/options", params=ask).json()
    assert (answer["symbol"], answer["outcome"], answer["call_volume"]) == ("AAPL", "found", 5700)
    # Prices cross as text, so no float is made of them on the way.
    assert answer["expirations"][0]["move_pct"] == "1.88"
    assert options_off({"MARKET_DATA_PROVIDER": "alpaca", "ALPACA_API_KEY": "k"}) is not None
    assert client.get("/market/symbols/options", params={**ask, "price": "0"}).status_code == 422
