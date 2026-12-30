"""Options on paper (M13f). Every answer comes from a server on this machine, in the shapes the
broker documents. Alpaca is never asked, and nothing here sends an order anywhere."""

import json
import threading
from datetime import UTC, date, datetime
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, HTTPServer
from urllib.parse import parse_qs, urlsplit

import pytest
from fastapi.testclient import TestClient

from finances_ai.app import app
from finances_ai.market import AlpacaBroker, BrokerError, FakeBroker
from finances_ai.market import broker as module
from finances_ai.market.options import AlpacaOptions
from finances_ai.models import OrderRequest
from finances_ai.occ import contract_name

client = TestClient(app)

CALL = "AAPL270115C00350000"
PUT = "AAPL270115P00300000"
JANUARY = date(2027, 1, 15)


def listed(symbol=CALL, **changes):
    """One contract as GET /v2/options/contracts gives it."""
    kind = "call" if "C0" in symbol else "put"
    return {
        "id": "a-1",
        "symbol": symbol,
        "name": "AAPL Jan 15 2027 350 Call",
        "status": "active",
        "tradable": True,
        "expiration_date": "2027-01-15",
        "root_symbol": "AAPL",
        "underlying_symbol": "AAPL",
        "type": kind,
        "style": "american",
        "strike_price": str(Decimal(int(symbol[-8:])) / 1000),
        "multiplier": "100",
        "size": "100",
        "open_interest": "6",
        "open_interest_date": "2026-12-28",
        "close_price": "3.10",
        "close_price_date": "2026-12-28",
        **changes,
    }


ACCOUNT = {
    "status": "ACTIVE",
    "options_approved_level": 3,
    "options_trading_level": 1,
    "options_buying_power": "60000.50",
    "cash": "70000",
    "buying_power": "140000",
}
SHARES = {
    "symbol": "AAPL",
    "asset_class": "us_equity",
    "qty": "200",
    "qty_available": "100",
    "avg_entry_price": "300.25",
    "market_value": "69000",
    "side": "long",
}
SOLD = {
    "symbol": CALL,
    "asset_class": "us_option",
    "qty": "-1",
    "qty_available": "-1",
    "avg_entry_price": "3.05",
    "market_value": "-310",
    "side": "short",
}
SENT = {"id": "b-1", "status": "accepted", "filled_qty": "0", "filled_avg_price": None}


class Handler(BaseHTTPRequestHandler):
    answers: dict = {}
    seen: list = []

    def _answer(self):
        parts = urlsplit(self.path)
        # The broker class refuses an address without "paper-api" in it, here as anywhere.
        path = parts.path.removeprefix("/paper-api")
        params = {k: v[0] for k, v in parse_qs(parts.query).items()}
        body = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        self.seen.append((self.command, path, params, json.loads(body) if body else None))
        answer = self.answers.get(path, (404, {"message": "not here"}))
        status, body = answer(params) if callable(answer) else answer
        payload = (body if isinstance(body, str) else json.dumps(body)).encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    do_GET = do_POST = _answer

    def log_message(self, *_):
        pass


class Local:
    def __init__(self):
        self.handler = type("H", (Handler,), {"answers": {}, "seen": []})
        self.server = HTTPServer(("127.0.0.1", 0), self.handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.server.server_port}"
        self.broker = AlpacaBroker("key", "secret", base_url=f"{self.url}/paper-api")

    def answer(self, path, status, body):
        self.handler.answers[path] = (status, body)

    @property
    def seen(self):
        return self.handler.seen


@pytest.fixture
def alpaca():
    local = Local()
    yield local
    local.server.shutdown()
    local.server.server_close()


# ---------- the contract ----------


@pytest.mark.parametrize(
    ("asked", "name"),
    [
        (("AAPL", JANUARY, "call", Decimal("350")), CALL),
        (("AAPL", JANUARY, "put", Decimal("300.0000")), PUT),
        (("BRK.B", JANUARY, "call", Decimal("492.5")), "BRKB270115C00492500"),
        (("AAPL", JANUARY, "call", Decimal("350.0001")), None),
        (("AAPL", JANUARY, "call", Decimal("100000")), None),
    ],
)
def test_a_contract_is_named_from_what_it_is(asked, name):
    assert contract_name(*asked) == name


def test_one_contract_is_found_by_its_name(alpaca):
    alpaca.answer(f"/v2/options/contracts/{CALL}", 200, listed())

    found = alpaca.broker.option_contract(CALL, "AAPL")

    assert (found.symbol, found.underlying, found.kind) == (CALL, "AAPL", "call")
    assert (found.expires_on, found.strike, found.shares) == (JANUARY, Decimal("350"), 100)
    assert (found.status, found.tradable) == ("active", True)
    assert (found.close_price, found.open_interest) == (Decimal("3.10"), 6)


def test_a_contract_nobody_lists_is_none_and_not_a_failure(alpaca):
    alpaca.answer(f"/v2/options/contracts/{CALL}", 404, {"message": "option contract not found"})

    assert alpaca.broker.option_contract(CALL, "AAPL") is None


def test_an_inactive_contract_is_passed_on_as_it_is_and_never_offered(alpaca):
    gone = listed(status="inactive", tradable=False)
    alpaca.answer(f"/v2/options/contracts/{CALL}", 200, gone)
    alpaca.answer("/v2/options/contracts", 200, {"option_contracts": [gone]})

    one = alpaca.broker.option_contract(CALL, "AAPL")
    assert (one.status, one.tradable) == ("inactive", False)
    assert alpaca.broker.option_contracts("AAPL", "call", JANUARY).contracts == []


def test_a_contract_that_could_not_be_asked_about_is_not_one_that_is_missing(alpaca):
    path = f"/v2/options/contracts/{CALL}"
    alpaca.answer(path, 500, {"message": "internal"})
    with pytest.raises(BrokerError, match="Alpaca answered 500: internal"):
        alpaca.broker.option_contract(CALL, "AAPL")
    alpaca.answer(path, 200, "not json")
    with pytest.raises(BrokerError, match="could not be read"):
        alpaca.broker.option_contract(CALL, "AAPL")
    alpaca.answer(path, 200, listed(strike_price=None))
    with pytest.raises(BrokerError, match="could not be read"):
        alpaca.broker.option_contract(CALL, "AAPL")
    alpaca.answer(path, 200, listed(PUT))
    with pytest.raises(BrokerError, match="another option contract"):
        alpaca.broker.option_contract(CALL, "AAPL")


def test_the_strikes_of_one_expiration_lowest_first_over_two_pages(alpaca):
    higher, lower = listed("AAPL270115C00360000"), listed()
    changed = listed("AAPL1270115C00350000", size="150")
    pages = {None: ([higher, changed], "next"), "next": ([lower], None)}

    def answer(params):
        rows, token = pages[params.get("page_token")]
        return 200, {"option_contracts": rows, "next_page_token": token}

    alpaca.handler.answers["/v2/options/contracts"] = answer

    found = alpaca.broker.option_contracts("AAPL", "call", JANUARY)

    # One for something other than 100 shares is left out.
    assert [c.strike for c in found.contracts] == [Decimal("350"), Decimal("360")]
    assert found.whole is True
    _, _, params, _ = alpaca.seen[0]
    assert params == {
        "underlying_symbols": "AAPL",
        "type": "call",
        "expiration_date_gte": "2027-01-15",
        "expiration_date_lte": "2027-01-15",
        "limit": "1000",
    }


def test_the_expirations_are_each_day_once_and_a_cut_list_says_so(alpaca, monkeypatch):
    class Frozen(datetime):
        @classmethod
        def now(cls, tz=None):
            return datetime(2026, 12, 30, 15, 0, tzinfo=UTC).astimezone(tz)

    monkeypatch.setattr(module, "datetime", Frozen)
    monkeypatch.setattr(module, "OPTION_MOST_PAGES", 1)
    rows = [
        listed("AAPL270219C00350000", expiration_date="2027-02-19"),
        listed(),
        listed("AAPL270115C00360000"),
    ]
    alpaca.answer(
        "/v2/options/contracts", 200, {"option_contracts": rows, "next_page_token": "more"}
    )

    found = alpaca.broker.option_expirations("AAPL", "call")

    assert found.expirations == [JANUARY, date(2027, 2, 19)]
    assert found.whole is False
    # From tomorrow, a year ahead. Without an end the broker gives only the next weekend's.
    params = alpaca.seen[0][2]
    assert params["expiration_date_gte"] == "2026-12-31"
    assert params["expiration_date_lte"] == "2027-12-30"


# ---------- the paper account ----------


def test_the_account_and_its_positions(alpaca):
    alpaca.answer("/v2/account", 200, ACCOUNT)
    alpaca.answer("/v2/positions", 200, [SHARES, SOLD])

    found = alpaca.broker.paper_account()

    # The level it may trade at, not the higher one it was approved for.
    assert found.options_level == 1
    assert found.options_buying_power == Decimal("60000.50")
    shares, sold = found.positions
    assert (shares.quantity, shares.quantity_available) == (Decimal(200), Decimal(100))
    assert (shares.average_entry_price, shares.kind) == (Decimal("300.25"), None)
    assert (sold.quantity, sold.average_entry_price) == (Decimal(-1), Decimal("3.05"))
    assert (sold.root, sold.kind, sold.expires_on, sold.strike) == (
        "AAPL",
        "call",
        JANUARY,
        Decimal(350),
    )


def test_what_the_account_does_not_say_is_null_and_never_zero(alpaca):
    alpaca.answer("/v2/account", 200, {"status": "ACTIVE"})
    alpaca.answer("/v2/positions", 200, [])

    found = alpaca.broker.paper_account()

    assert (found.options_level, found.options_buying_power, found.cash) == (None, None, None)


@pytest.mark.parametrize("bad", [{**SOLD, "qty": "x"}, {**SOLD, "symbol": "AAPL"}, "nonsense"])
def test_a_position_that_cannot_be_read_is_a_refusal_and_not_left_out(alpaca, bad):
    alpaca.answer("/v2/account", 200, ACCOUNT)
    alpaca.answer("/v2/positions", 200, [SHARES, bad])

    with pytest.raises(BrokerError, match="could not be read"):
        alpaca.broker.paper_account()


# ---------- the order ----------


@pytest.mark.parametrize(
    ("symbol", "side", "contracts", "limit"),
    [(CALL, "sell", "2", "3.1"), (PUT, "sell", "1", "4.25"), (CALL, "buy", "2", "1.05")],
    ids=["covered call", "cash-secured put", "buy to close"],
)
def test_an_option_order_is_sent_exactly_so(alpaca, symbol, side, contracts, limit):
    alpaca.answer("/v2/orders", 200, SENT)

    sent = alpaca.broker.submit(
        OrderRequest(
            client_order_id="fm-1",
            symbol=symbol,
            side=side,
            quantity=Decimal(contracts),
            order_type="limit",
            limit_price=Decimal(limit),
        )
    )

    assert (sent.broker_order_id, sent.status) == ("b-1", "accepted")
    assert alpaca.seen == [
        (
            "POST",
            "/v2/orders",
            {},
            {
                "symbol": symbol,
                "qty": contracts,
                "side": side,
                "type": "limit",
                "time_in_force": "day",
                "client_order_id": "fm-1",
                "limit_price": limit,
            },
        )
    ]


@pytest.mark.parametrize("status", [403, 422])
def test_the_brokers_refusal_is_passed_on_in_its_words(alpaca, status):
    words = "account not eligible to trade uncovered option contracts"
    alpaca.answer("/v2/orders", status, {"code": 40310000, "message": words})

    with pytest.raises(BrokerError, match=f"Alpaca rejected the order: {words}"):
        alpaca.broker.submit(option_order())


def test_a_refused_key_is_still_said_to_be_the_key(alpaca):
    for status, body in ((401, {"message": "unauthorized."}), (403, {"message": "forbidden."})):
        alpaca.answer("/v2/orders", status, body)
        with pytest.raises(BrokerError, match="refused the API key"):
            alpaca.broker.submit(option_order())


def option_order(**changes):
    fields = {
        "client_order_id": "fm-1",
        "symbol": CALL,
        "side": "sell",
        "quantity": Decimal(1),
        "order_type": "limit",
        "limit_price": Decimal("3.10"),
    }
    return OrderRequest(**{**fields, **changes})


@pytest.mark.parametrize(
    ("changes", "why"),
    [
        ({"order_type": "market", "limit_price": None}, "needs a limit price"),
        ({"quantity": Decimal("1.5")}, "whole contracts"),
        ({"time_in_force": "gtc"}, "good for the day only"),
        # Sixteen letters long, so it would pass for a ticker.
        ({"symbol": "T270115C00022000", "quantity": Decimal("0.5")}, "whole contracts"),
    ],
)
def test_the_wire_refuses_an_option_order_that_is_not_one(changes, why):
    with pytest.raises(ValueError, match=why):
        option_order(**changes)


# ---------- the estimate ----------


def test_an_estimated_bid_and_ask_come_with_their_time(alpaca):
    snapshots = {
        CALL: {"latestQuote": {"bp": 3.0, "ap": 3.2, "t": "2026-12-30T15:00:03.5Z"}},
        PUT: {"latestQuote": {"bp": 0, "ap": 4.4, "t": "2026-12-30T15:00:03.5Z"}},
        "AAPL270115C00360000": {"latestTrade": {"p": 2}},
    }
    path = "/v1beta1/options/snapshots/AAPL"
    alpaca.answer(path, 200, {"snapshots": snapshots, "next_page_token": None})
    reader = AlpacaOptions("key", "secret", alpaca.url, alpaca.url)

    found = reader.quote("AAPL", "call", JANUARY, Decimal(350))
    assert (found.outcome, found.bid, found.ask) == ("found", Decimal("3.0"), Decimal("3.2"))
    assert found.as_of == datetime(2026, 12, 30, 15, 0, 3, 500000, tzinfo=UTC)
    assert alpaca.seen[0][2]["feed"] == "indicative"

    one_side = reader.quote("AAPL", "put", JANUARY, Decimal(300))
    assert (one_side.outcome, one_side.bid, one_side.ask) == ("found", None, Decimal("4.4"))
    assert reader.quote("AAPL", "call", JANUARY, Decimal(360)).outcome == "no_quote"
    assert reader.quote("AAPL", "call", JANUARY, Decimal(990)).outcome == "no_quote"

    alpaca.answer(path, 429, {"message": "too many"})
    refused = reader.quote("AAPL", "call", JANUARY, Decimal(350))
    assert (refused.outcome, refused.bid) == ("could_not_ask", None)
    assert "request limit" in refused.detail


# ---------- the endpoints ----------

ONE = {"underlying": "AAPL", "kind": "call", "expires_on": "2027-01-15", "strike": "350"}


def test_with_no_broker_every_question_is_refused_as_an_order_is(monkeypatch):
    monkeypatch.delenv("TRADING_BROKER", raising=False)

    for path, params in (
        ("/broker/options/expirations", {"underlying": "AAPL", "kind": "call"}),
        ("/broker/options/contracts", {k: v for k, v in ONE.items() if k != "strike"}),
        ("/broker/options/contract", ONE),
        ("/broker/paper-account", {}),
    ):
        answer = client.get(path, params=params)
        assert answer.status_code == 503, path
        assert "TRADING_BROKER" in answer.json()["detail"]
    sent = client.post(
        "/broker/orders",
        json={
            "client_order_id": "fm-1",
            "symbol": CALL,
            "side": "sell",
            "quantity": "1",
            "order_type": "limit",
            "limit_price": "3.10",
        },
    )
    assert sent.status_code == 503


def test_with_no_keys_the_paper_broker_refuses(monkeypatch):
    monkeypatch.setenv("TRADING_BROKER", "alpaca_paper")
    monkeypatch.delenv("ALPACA_API_KEY", raising=False)
    monkeypatch.delenv("ALPACA_API_SECRET", raising=False)

    answer = client.get("/broker/paper-account")

    assert answer.status_code == 502
    assert "ALPACA_API_KEY" in answer.json()["detail"]


def test_with_no_source_of_options_the_estimate_says_why(monkeypatch):
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "none")
    params = {**{k: v for k, v in ONE.items() if k != "underlying"}, "symbol": "AAPL"}

    answer = client.get("/market/symbols/options/quote", params=params)

    assert answer.status_code == 503
    assert "options watch is off" in answer.json()["detail"]


def test_the_fake_broker_lists_sells_and_buys_back(monkeypatch):
    monkeypatch.setenv("TRADING_BROKER", "fake")
    monkeypatch.setattr(module, "_fake_singleton", FakeBroker())
    kind = {"underlying": "AAPL", "kind": "call"}
    day = client.get("/broker/options/expirations", params=kind).json()["expirations"][0]
    strikes = client.get("/broker/options/contracts", params={**kind, "expires_on": day}).json()
    chosen = strikes["contracts"][0]
    asked = {**kind, "expires_on": day, "strike": chosen["strike"]}
    one = client.get("/broker/options/contract", params=asked).json()["contract"]
    assert one == chosen
    missing = client.get("/broker/options/contract", params={**asked, "strike": "1"})
    assert missing.json() == {"contract": None}

    def fill(side, limit):
        body = {
            "client_order_id": f"fm-{side}",
            "symbol": one["symbol"],
            "side": side,
            "quantity": "1",
            "order_type": "limit",
            "limit_price": limit,
        }
        order = client.post("/broker/orders", json=body).json()["broker_order_id"]
        return [client.get(f"/broker/orders/{order}").json()["status"] for _ in range(2)]

    def options():
        positions = client.get("/broker/paper-account").json()["positions"]
        return [(p["symbol"], p["quantity"]) for p in positions if p["asset_class"] == "us_option"]

    assert fill("sell", "3.10") == ["accepted", "filled"]
    assert options() == [(one["symbol"], "-1")]
    fill("buy", "1.00")
    assert options() == []
