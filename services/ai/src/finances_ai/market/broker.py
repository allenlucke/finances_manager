"""Order execution: the one place an order leaves this system (M7b, D-18).

A broker answers four things: is trading possible right now (``status``), send this order
(``submit``), what happened to it (``lookup``), and stop it (``cancel``). The Java API owns the
order's life — draft, confirmed, submitted, filled — and asks here only for the two steps that touch
a broker. This module never decides whether an order should be sent; that decision, the
confirmation, the daily cap and the kill switch all live on the API side, where they are tested
against a database. Here there is only the wire.

Two brokers. ``AlpacaBroker`` talks to Alpaca's PAPER endpoint and only that: the live endpoint is
not a configuration option in this release, on purpose. ``FakeBroker`` accepts everything, fills at
the fake provider's price on the next lookup, and marks every order ``fake`` so nothing it does can
be mistaken for an execution.

Since M13f a broker also answers three questions about options, all of them reads: which contracts
it has, what one contract is, and what the paper account holds. An option order itself is
``submit`` with a contract's name for its symbol.

Quantities and prices are ``Decimal`` and travel as strings. Never floats.
"""

from __future__ import annotations

import contextlib
import os
from collections.abc import Iterator
from datetime import UTC, date, datetime, timedelta
from decimal import Decimal
from urllib.parse import quote
from uuid import uuid4

import httpx

from finances_ai.market.provider import NEW_YORK, FakeProvider, _decimal
from finances_ai.market.trading_days import is_trading_day
from finances_ai.models import BrokerOrder, BrokerStatus, OrderRequest
from finances_ai.occ import contract_name, parse_contract
from finances_ai.option_models import (
    OptionContract,
    OptionContracts,
    OptionExpirations,
    PaperAccount,
    PaperPosition,
)

BROKER_VARIABLE = "TRADING_BROKER"
ALPACA_PAPER_URL = "https://paper-api.alpaca.markets"

# How far ahead an expiration is offered, and how much of the broker's list is read for it.
OPTION_DAYS_AHEAD = 365
OPTION_PAGE = 1000
OPTION_MOST_PAGES = 10

# Alpaca's order statuses, folded to the handful the API's state machine understands.
_OPEN = {"new", "accepted", "pending_new", "accepted_for_bidding", "partially_filled", "held"}
_DONE = {"filled"}
_GONE = {
    "canceled",
    "cancelled",
    "expired",
    "rejected",
    "done_for_day",
    "replaced",
    "stopped",
    "suspended",
    "pending_cancel",
    "pending_replace",
    "calculated",
}


class BrokerError(RuntimeError):
    """The broker answered, and the answer was a refusal or nonsense."""


class BrokerUnavailable(RuntimeError):
    """No broker is configured. Trading is off; the API reads this as a state, not a fault."""

    def __init__(self) -> None:
        super().__init__(
            f"{BROKER_VARIABLE} is 'none'. Set it to 'alpaca_paper' with ALPACA_API_KEY and "
            "ALPACA_API_SECRET to send paper orders, or 'fake' for a stack with no broker."
        )


def _fold(status: str) -> str:
    lowered = (status or "").lower()
    if lowered in _DONE:
        return "filled"
    if lowered in _OPEN:
        return "partially_filled" if lowered == "partially_filled" else "accepted"
    if lowered in _GONE:
        return "cancelled" if lowered in ("canceled", "cancelled", "pending_cancel") else lowered
    return lowered or "unknown"


class FakeBroker:
    """Accepts everything, fills on the next lookup at the fake provider's price."""

    name = "fake"

    def __init__(self) -> None:
        self._orders: dict[str, tuple[OrderRequest, int]] = {}
        self._prices = FakeProvider()

    def status(self) -> BrokerStatus:
        return BrokerStatus(
            broker=self.name,
            available=True,
            paper=True,
            market_open=True,
            detail="Fake broker: every order is accepted and filled on the next lookup.",
        )

    def submit(self, order: OrderRequest) -> BrokerOrder:
        broker_id = f"fake-{uuid4().hex[:12]}"
        self._orders[broker_id] = (order, 0)
        return BrokerOrder(
            broker=self.name,
            broker_order_id=broker_id,
            status="accepted",
            submitted_at=datetime.now(UTC),
            filled_quantity=Decimal(0),
        )

    def lookup(self, broker_order_id: str) -> BrokerOrder:
        if broker_order_id not in self._orders:
            raise BrokerError(f"Fake broker knows no order {broker_order_id}")
        order, looks = self._orders[broker_order_id]
        self._orders[broker_order_id] = (order, looks + 1)
        if looks == 0:
            return BrokerOrder(
                broker=self.name,
                broker_order_id=broker_order_id,
                status="accepted",
                filled_quantity=Decimal(0),
            )
        price = order.limit_price or self._prices.quotes([order.symbol])[0][0].price
        return BrokerOrder(
            broker=self.name,
            broker_order_id=broker_order_id,
            status="filled",
            filled_quantity=order.quantity,
            filled_avg_price=price,
            filled_at=datetime.now(UTC),
        )

    def cancel(self, broker_order_id: str) -> BrokerOrder:
        if broker_order_id not in self._orders:
            raise BrokerError(f"Fake broker knows no order {broker_order_id}")
        order, _ = self._orders.pop(broker_order_id)
        return BrokerOrder(
            broker=self.name,
            broker_order_id=broker_order_id,
            status="cancelled",
            filled_quantity=Decimal(0),
        )

    def option_expirations(self, underlying: str, kind: str) -> OptionExpirations:
        """The next eight Fridays the exchange is open."""
        today = datetime.now(NEW_YORK).date()
        friday = today + timedelta(days=(4 - today.weekday()) % 7 or 7)
        fridays = [friday + timedelta(weeks=n) for n in range(9)]
        return OptionExpirations(expirations=[d for d in fridays if is_trading_day(d)][:8])

    def option_contracts(self, underlying: str, kind: str, expires_on: date) -> OptionContracts:
        """Eleven strikes around the fake price, in steps a real list would have."""
        if expires_on not in self.option_expirations(underlying, kind).expirations:
            return OptionContracts(contracts=[])
        price = FakeProvider.price_of(underlying)[0]
        step = Decimal(5) if price >= 50 else Decimal(1) if price >= 10 else Decimal("0.5")
        middle = (price / step).to_integral_value() * step
        contracts = []
        for n in range(-5, 6):
            strike = middle + n * step
            name = contract_name(underlying, expires_on, kind, strike)
            if name:
                contracts.append(
                    OptionContract(
                        symbol=name,
                        underlying=underlying,
                        kind=kind,
                        expires_on=expires_on,
                        strike=strike,
                        status="active",
                        tradable=True,
                        shares=100,
                    )
                )
        return OptionContracts(contracts=contracts)

    def option_contract(self, name: str, underlying: str) -> OptionContract | None:
        asked = parse_contract(name)
        listed = self.option_contracts(underlying, asked.kind, asked.expires_on).contracts
        return next((c for c in listed if c.symbol == name), None)

    def paper_account(self) -> PaperAccount:
        """200 made-up shares of AAPL and $100,000, and whatever the filled options left."""
        held: dict[str, tuple[Decimal, Decimal]] = {}
        for order, looks in self._orders.values():
            if looks < 2 or parse_contract(order.symbol) is None:
                continue
            quantity, _ = held.get(order.symbol, (Decimal(0), Decimal(0)))
            signed = order.quantity if order.side == "buy" else -order.quantity
            held[order.symbol] = (quantity + signed, order.limit_price)
        positions = [
            PaperPosition(
                symbol="AAPL",
                asset_class="us_equity",
                quantity=Decimal(200),
                quantity_available=Decimal(200),
                average_entry_price=Decimal(150),
            )
        ]
        positions += [
            _position(name, "us_option", quantity, None, price)
            for name, (quantity, price) in held.items()
            if quantity
        ]
        return PaperAccount(
            broker=self.name,
            options_level=1,
            options_buying_power=Decimal(100000),
            cash=Decimal(100000),
            positions=positions,
        )


class AlpacaBroker:
    """Alpaca's paper-trading API. The live URL is deliberately not a parameter."""

    name = "alpaca_paper"

    def __init__(
        self,
        key: str,
        secret: str,
        transport: httpx.BaseTransport | None = None,
        base_url: str = ALPACA_PAPER_URL,
    ) -> None:
        if not key or not secret:
            raise BrokerError("Alpaca needs ALPACA_API_KEY and ALPACA_API_SECRET")
        if "paper-api" not in base_url:
            # Belt and braces: even a test may not point this class at a live endpoint.
            raise BrokerError("This release trades on Alpaca's paper endpoint only")
        self._client = httpx.Client(
            base_url=base_url,
            headers={"APCA-API-KEY-ID": key, "APCA-API-SECRET-KEY": secret},
            timeout=15.0,
            transport=transport,
        )

    def _call(self, method: str, path: str, missing_ok: bool = False, **kwargs) -> httpx.Response:
        try:
            response = self._client.request(method, path, **kwargs)
        except httpx.HTTPError as exc:
            raise BrokerError(f"Alpaca could not be reached ({type(exc).__name__})") from exc
        if response.status_code == 404 and missing_ok:
            return response
        if response.status_code == 429:
            raise BrokerError("Alpaca rate limit reached; try again shortly")
        if response.status_code >= 400:
            words = None
            with contextlib.suppress(ValueError, AttributeError):
                words = response.json().get("message")
            # A bad key is answered "forbidden." and so, with another reason, is an order the
            # account cannot cover. Only the second is about the order.
            about_the_key = not words or str(words).strip().rstrip(".").lower() in (
                "forbidden",
                "unauthorized",
            )
            if response.status_code == 401 or (response.status_code == 403 and about_the_key):
                raise BrokerError("Alpaca refused the API key")
            if method == "POST" and response.status_code in (403, 422):
                raise BrokerError(f"Alpaca rejected the order: {words or 'no reason given'}")
            raise BrokerError(
                f"Alpaca answered {response.status_code}" + (f": {words}" if words else "")
            )
        return response

    def status(self) -> BrokerStatus:
        account = self._call("GET", "/v2/account").json()
        clock = self._call("GET", "/v2/clock").json()
        return BrokerStatus(
            broker=self.name,
            available=True,
            paper=True,
            market_open=bool(clock.get("is_open")),
            buying_power=_decimal(account.get("buying_power")),
            portfolio_value=_decimal(account.get("portfolio_value")),
            detail=f"Alpaca paper account {account.get('status', '?')}; next open "
            f"{clock.get('next_open', '?')}",
        )

    def submit(self, order: OrderRequest) -> BrokerOrder:
        body = {
            "symbol": order.symbol,
            "qty": str(order.quantity),
            "side": order.side,
            "type": order.order_type,
            "time_in_force": order.time_in_force,
            # The API's own id, so a retry after a timeout cannot place the order twice.
            "client_order_id": order.client_order_id,
        }
        if order.order_type == "limit":
            body["limit_price"] = str(order.limit_price)
        return self._to_order(self._call("POST", "/v2/orders", json=body).json())

    def lookup(self, broker_order_id: str) -> BrokerOrder:
        return self._to_order(self._call("GET", f"/v2/orders/{broker_order_id}").json())

    def cancel(self, broker_order_id: str) -> BrokerOrder:
        self._call("DELETE", f"/v2/orders/{broker_order_id}")
        return self.lookup(broker_order_id)

    def option_expirations(self, underlying: str, kind: str) -> OptionExpirations:
        today = datetime.now(NEW_YORK).date()
        rows, whole = self._contracts(
            underlying, kind, today + timedelta(days=1), today + timedelta(days=OPTION_DAYS_AHEAD)
        )
        return OptionExpirations(expirations=sorted({c.expires_on for c in rows}), whole=whole)

    def option_contracts(self, underlying: str, kind: str, expires_on: date) -> OptionContracts:
        rows, whole = self._contracts(underlying, kind, expires_on, expires_on)
        return OptionContracts(contracts=sorted(rows, key=lambda c: c.strike), whole=whole)

    def option_contract(self, name: str, underlying: str) -> OptionContract | None:
        """The one contract, whatever state it is in, or None when Alpaca has no such contract."""
        response = self._call(
            "GET", f"/v2/options/contracts/{quote(name, safe='')}", missing_ok=True
        )
        if response.status_code == 404:
            return None
        found = _contract(_json(response))
        if found.symbol != name:
            raise BrokerError("Alpaca answered about another option contract")
        return found

    def _contracts(
        self, underlying: str, kind: str, first: date, last: date
    ) -> tuple[list[OptionContract], bool]:
        """Those that can be traded and deliver 100 shares, and whether that was all of them."""
        params = {
            "underlying_symbols": underlying,
            "type": kind,
            "expiration_date_gte": first.isoformat(),
            "expiration_date_lte": last.isoformat(),
            "limit": OPTION_PAGE,
        }
        found = []
        whole = False
        for body in self._pages(params):
            rows = body.get("option_contracts")
            if not isinstance(rows, list):
                raise BrokerError("Alpaca answered without a list of option contracts")
            found += [_contract(row) for row in rows]
            whole = not body.get("next_page_token")
        ordinary = [
            c
            for c in found
            if c.status == "active"
            and c.tradable
            and c.shares == 100
            and c.kind == kind
            and first <= c.expires_on <= last
            and c.symbol == contract_name(underlying, c.expires_on, kind, c.strike)
        ]
        return ordinary, whole

    def _pages(self, params: dict) -> Iterator[dict]:
        token = None
        for _ in range(OPTION_MOST_PAGES):
            asked = {**params, "page_token": token} if token else params
            body = _json(self._call("GET", "/v2/options/contracts", params=asked))
            if not isinstance(body, dict):
                raise BrokerError("Alpaca answered something that could not be read")
            yield body
            token = body.get("next_page_token")
            if not token:
                return

    def paper_account(self) -> PaperAccount:
        account = _json(self._call("GET", "/v2/account"))
        rows = _json(self._call("GET", "/v2/positions"))
        if not isinstance(account, dict) or not isinstance(rows, list):
            raise BrokerError("Alpaca answered something that could not be read")
        level = account.get("options_trading_level", account.get("options_approved_level"))
        return PaperAccount(
            broker=self.name,
            options_level=None if level is None else int(_figure(level, "options level")),
            options_buying_power=_maybe(account.get("options_buying_power"), "buying power"),
            cash=_maybe(account.get("cash"), "cash"),
            positions=[self._position(row) for row in rows],
        )

    @staticmethod
    def _position(row: object) -> PaperPosition:
        """One that cannot be read is a refusal. Left out, it could make shares look free."""
        if not isinstance(row, dict) or not row.get("symbol"):
            raise BrokerError("Alpaca sent a position that could not be read")
        quantity = _figure(row.get("qty"), "quantity")
        return _position(
            str(row["symbol"]),
            str(row.get("asset_class", "")),
            -abs(quantity) if row.get("side") == "short" else quantity,
            _maybe(row.get("qty_available"), "quantity"),
            _maybe(row.get("avg_entry_price"), "price"),
        )

    def _to_order(self, body: dict) -> BrokerOrder:
        def when(key: str) -> datetime | None:
            value = body.get(key)
            if not value:
                return None
            try:
                return datetime.fromisoformat(str(value).replace("Z", "+00:00"))
            except ValueError:
                return None

        return BrokerOrder(
            broker=self.name,
            broker_order_id=str(body.get("id")),
            status=_fold(str(body.get("status", ""))),
            broker_status=str(body.get("status", "")),
            submitted_at=when("submitted_at"),
            filled_at=when("filled_at"),
            filled_quantity=_decimal(body.get("filled_qty")) or Decimal(0),
            filled_avg_price=_decimal(body.get("filled_avg_price")),
        )


def _json(response: httpx.Response) -> object:
    try:
        return response.json()
    except ValueError as exc:
        raise BrokerError("Alpaca answered something that could not be read") from exc


def _figure(value: object, what: str) -> Decimal:
    number = _decimal(value)
    if number is None or not number.is_finite():
        raise BrokerError(f"Alpaca sent a {what} that could not be read")
    return number


def _maybe(value: object, what: str) -> Decimal | None:
    return None if value is None else _figure(value, what)


def _contract(row: object) -> OptionContract:
    try:
        interest = row.get("open_interest")
        closed = row.get("close_price_date")
        return OptionContract(
            symbol=row["symbol"],
            underlying=row["underlying_symbol"],
            kind=row["type"],
            expires_on=row["expiration_date"],
            strike=_figure(row["strike_price"], "strike"),
            status=row["status"],
            tradable=row["tradable"],
            shares=int(_figure(row.get("size", "100"), "contract size")),
            close_price=_maybe(row.get("close_price"), "price"),
            close_date=closed,
            open_interest=None if interest is None else int(_figure(interest, "open interest")),
        )
    except (AttributeError, KeyError, TypeError, ValueError) as exc:
        raise BrokerError("Alpaca sent an option contract that could not be read") from exc


def _position(
    symbol: str,
    asset_class: str,
    quantity: Decimal,
    available: Decimal | None,
    price: Decimal | None,
) -> PaperPosition:
    contract = parse_contract(symbol) if asset_class == "us_option" else None
    if asset_class == "us_option" and contract is None:
        raise BrokerError("The broker sent an option position that could not be read")
    return PaperPosition(
        symbol=symbol,
        asset_class=asset_class,
        quantity=quantity,
        quantity_available=available,
        average_entry_price=price,
        root=contract.root if contract else None,
        kind=contract.kind if contract else None,
        expires_on=contract.expires_on if contract else None,
        strike=contract.strike if contract else None,
    )


_fake_singleton: FakeBroker | None = None


def broker_from_env(environ: dict[str, str] | None = None):
    """The configured broker, or ``BrokerUnavailable``. The fake keeps state within the process."""
    global _fake_singleton
    env = os.environ if environ is None else environ
    choice = env.get(BROKER_VARIABLE, "none").strip().lower()
    if choice in ("", "none", "off"):
        raise BrokerUnavailable()
    if choice == "fake":
        if _fake_singleton is None:
            _fake_singleton = FakeBroker()
        return _fake_singleton
    if choice == "alpaca_paper":
        return AlpacaBroker(
            key=env.get("ALPACA_API_KEY", ""), secret=env.get("ALPACA_API_SECRET", "")
        )
    if choice in ("alpaca", "alpaca_live"):
        raise BrokerError(
            f"{BROKER_VARIABLE}={choice!r}: live trading is not a configuration option in this "
            "release. Use 'alpaca_paper'."
        )
    raise BrokerError(f"{BROKER_VARIABLE}={choice!r} is not a broker this service knows")
