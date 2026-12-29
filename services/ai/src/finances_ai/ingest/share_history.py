"""A share-level history of one account: what moved, in which fund, at what price.

Retirement providers do not offer such a file. People put one together from the statements, with
``Date``, ``Type``, ``Fund``, ``Ticker``, ``Shares``, ``Price`` and ``Amount`` in any order, and
sometimes ``Pay Date`` and ``Source``. It names no account, so somebody has to choose one.

What a row did is decided by its type, because the signs in such a file are whoever's wrote it:

* a contribution goes straight into a fund: shares come in and no cash is ever held (``in_kind``);
* a dividend paid is cash in, and its reinvestment is a purchase with that cash. A file that lists
  only the reinvestments has nothing to buy them with, so there each one is shares coming in;
* a fee is money out however it is signed. With shares on its row, the shares left to pay it. When
  the fee has a row of its own as well, the row with shares is the sale that paid for it;
* a type this reader does not know is read by its signs, and the file says so.

A row that moved something nobody can read is kept as a hole, because what was held before it is
then unknown. A row whose shares were rounded to 0 was read: it moved less than the file can show.
It is left out and counted, as long as its dollars are no more than rounding can hide.
"""

from __future__ import annotations

import re
from collections.abc import Callable
from dataclasses import dataclass
from datetime import date
from decimal import ROUND_UP, Decimal

from finances_ai.ingest.common import (
    CASH_SYMBOLS,
    MONEY_FUND,
    clean_symbol,
    dedupe_key,
    last_four,
    left_out,
    normalize_description,
    parse_optional_money,
    quoted,
)
from finances_ai.ingest.csv_dates import parse_date, resolve_date_formats, try_date
from finances_ai.models import (
    Coverage,
    ParsedMovement,
    ParsedTransaction,
    ParseResult,
    TransactionDirection,
)

NAME = "share_history"
LABEL = "a history of a retirement plan's shares, with columns for date, shares, price and amount"

_REQUIRED = frozenset({"date", "shares", "price", "amount"})
_DATE_FORMATS = ("%Y-%m-%d", "%m/%d/%Y", "%m/%d/%y")

# A fee and the sale that paid for it can be dated some days apart.
_FEE_DAYS = 7
# Decimals of a share that such files show. A file that shows more is held to what it shows.
_SHARE_PLACES = 3
# Rows this near each other are taken to be written the same way.
_SAME_STATEMENT_DAYS = 31
_CENT = Decimal("0.01")
_NO_SHARE_COUNT = "not kept: it should move shares and has no share count"
_ACCOUNT_NUMBER = re.compile(r"^\s*\"?Account (?:Number|No\.?)\s*:\s*(\S+?)\"?\s*$", re.IGNORECASE)


def _words(pattern: str) -> re.Pattern[str]:
    return re.compile(pattern, re.IGNORECASE)


# In the order they are tried. "Capital gain distribution" is income and "distribution" is not.
_KINDS: tuple[tuple[str, re.Pattern[str]], ...] = (
    ("split", _words(r"\bsplit\b")),
    ("fee", _words(r"\b(fees?|expenses?|charges?)\b")),
    ("reinvestment", _words(r"\breinvest")),
    ("income", _words(r"\b(dividends?|interest|cap(ital)?\s+gains?)\b")),
    ("sale", _words(r"\b(sales?|sell|sold|redemptions?)\b")),
    ("purchase", _words(r"\b(buy|bought|purchased?)\b")),
    ("exchange", _words(r"\b(exchanged?|rebalanc\w*|reallocat\w*)\b")),
    ("withdrawal", _words(r"\b(withdraw(al|n)?s?|distributions?)\b")),
    (
        "contribution",
        _words(r"\b(contributions?|deferrals?|match|deposits?|rollovers?|transfers?)\b"),
    ),
)
_GIVEN_BACK = _words(r"\b(refund(ed)?|rebate[ds]?|credit(ed)?|revers(al|ed)|waive[rd])\b")


@dataclass
class _Row:
    line: int
    day: date
    pay_date: date | None
    type: str
    kind: str | None
    source: str
    fund: str
    symbol: str
    shares: Decimal
    price: Decimal | None
    amount: Decimal | None
    # The share count as the file has it: None when the cell is empty, which is not a zero.
    stated_shares: Decimal | None
    # Why the row cannot be used, or None.
    wrong: str | None

    @property
    def description(self) -> str:
        words = (self.type, f"({self.source})" if self.source else "", self.symbol or self.fund)
        return " ".join(word for word in words if word) or "No type given"

    @property
    def is_fee_alone(self) -> bool:
        # A fee taken in shares too few to show still states their price. It was not paid in cash.
        return self.kind == "fee" and not self.shares and not self.price and self.wrong is None


@dataclass
class _Moved:
    kind: str
    shares: Decimal = Decimal(0)
    cash: Decimal = Decimal(0)
    stated: Decimal | None = None
    flow: str | None = None


def _columns(row: list[str]) -> dict[str, int]:
    return {cell.strip().lower(): index for index, cell in enumerate(row) if cell.strip()}


def find_header(rows: list[list[str]]) -> int | None:
    """Which row is this layout's header, whatever order its columns are in. None when none is."""
    for index, row in enumerate(rows):
        columns = _columns(row)
        if columns.keys() >= _REQUIRED and ("ticker" in columns or "fund" in columns):
            return index
    return None


def read(
    rows: list[list[str]], header_index: int, account_ref: str, warnings: list[str]
) -> ParseResult:
    """Read every row below the header. ``warnings`` is what was already said about the file."""
    columns = _columns(rows[header_index])
    width = len(rows[header_index])

    def cell(values: list[str], name: str) -> str:
        index = columns.get(name)
        return values[index].strip() if index is not None and index < len(values) else ""

    body = [
        (header_index + offset + 2, values)
        for offset, values in enumerate(rows[header_index + 1 :])
        if any(value.strip() for value in values)
    ]
    formats, note = resolve_date_formats([cell(v, "date") for _, v in body], _DATE_FORMATS)
    if note:
        warnings.append(note)

    read_rows: list[_Row] = []
    for line, values in body:
        stated = cell(values, "date")
        if len(values) < width and try_date(stated, _DATE_FORMATS) is None:
            # Narrower than the header and no date: a note under the table.
            continue
        try:
            day = parse_date(stated, formats)
        except ValueError as exc:
            warnings.append(left_out(line, exc))
            continue
        read_rows.append(_read_row(line, day, lambda name, v=values: cell(v, name), formats))

    reinvested = any(r.kind == "reinvestment" for r in read_rows)
    shares_beside_cash = 0
    for row in read_rows:
        if (
            row.kind == "income"
            and row.shares
            and row.wrong is None
            and (reinvested or "payment" in row.type.lower())
        ):
            # The shares it was paid on. The ones it bought are on the reinvestment's own row.
            row.shares, row.price = Decimal(0), None
            shares_beside_cash += 1
    paid_in_cash = any(r.kind == "income" and r.amount and not r.shares for r in read_rows)
    fees_alone = [r.day for r in read_rows if r.is_fee_alone]

    shown = [(r.day, _places(r.stated_shares)) for r in read_rows if r.day is not None]
    rounded: list[_Row] = []
    movements: list[ParsedMovement] = []
    transactions: list[ParsedTransaction] = []
    unknown: dict[str, int] = {}
    for row in read_rows:
        moved = None
        if row.wrong is None:
            fee_apart = any(abs((row.day - day).days) <= _FEE_DAYS for day in fees_alone)
            moved, row.wrong = _what_it_did(row, fee_apart, paid_in_cash)
        # A file stitched from several statements can show three decimals in one year and six in the
        # next, so a row is held to what the rows of its own month show.
        places = max(
            [_SHARE_PLACES]
            + [
                p
                for day, p in shown
                if row.day and abs((day - row.day).days) <= _SAME_STATEMENT_DAYS
            ]
        )
        if row.wrong == _NO_SHARE_COUNT and _rounded_to_zero(row, places):
            rounded.append(row)
            continue
        if row.wrong is not None:
            warnings.append(f"line {row.line}: {row.wrong}")
            movements.append(_movement(row, _Moved("cash"), readable=False))
            continue
        assert moved is not None
        if row.kind is None:
            unknown[row.type or "(blank)"] = unknown.get(row.type or "(blank)", 0) + 1
        signed = moved.cash or ((moved.stated or Decimal(0)) * (1 if moved.shares > 0 else -1))
        if row.symbol in CASH_SYMBOLS or MONEY_FUND.match(row.symbol):
            # A money market share is a dollar. Buying one with cash changes nothing.
            moved = _Moved("cash", cash=moved.cash + moved.shares, flow=moved.flow)
        if moved.shares or moved.cash:
            movements.append(_movement(row, moved, readable=True))
        elif not signed:
            warnings.append(f"line {row.line}: left out, because it moves no shares and no money")
        if signed:
            transactions.append(_transaction(row, signed, moved.flow, account_ref))

    if rounded:
        one = len(rounded) == 1
        total = sum((abs(r.amount) for r in rounded if r.amount), Decimal(0))
        warnings.append(
            f"{len(rounded)} {'row' if one else 'rows'} moved less than a thousandth of a share"
            f"{'' if one else ' each'}, which the file shows as 0: ${total:,.2f}"
            f"{'. It is' if one else ' in all. They are'} left out."
        )
    if shares_beside_cash:
        one = shares_beside_cash == 1
        warnings.append(
            f"{shares_beside_cash} {'row lists' if one else 'rows list'} shares beside a dividend "
            "paid in cash. Those are the shares it was paid on, so they were not added."
        )
    for name, count in unknown.items():
        warnings.append(
            f"{count} row{'s' if count != 1 else ''} of a type this reader does not know, "
            f"{name!r}, went by {'their' if count != 1 else 'its'} signs: shares and money moving "
            "opposite ways are a trade, and the rest is money put in or taken out."
        )

    days = [r.day for r in read_rows]
    return ParseResult(
        source_format=NAME,
        transactions=transactions,
        warnings=warnings,
        movements=movements,
        rounded_to_zero=[_movement(r, _Moved("cash"), readable=False) for r in rounded],
        account_mask=_stated_account(rows[:header_index]),
        covers=Coverage(first_day=min(days), last_day=max(days), stated=False) if days else None,
    )


def _stated_account(preamble: list[list[str]]) -> str | None:
    for row in preamble:
        for cell in row:
            found = _ACCOUNT_NUMBER.match(cell)
            if found:
                return last_four(found.group(1))
    return None


def _read_row(line: int, day: date, cell: Callable[[str], str], formats: tuple[str, ...]) -> _Row:
    kind_of = cell("type")
    symbol = clean_symbol(cell("ticker"))
    row = _Row(
        line=line,
        day=day,
        # Informational, so one nobody can read costs nothing.
        pay_date=try_date(cell("pay date"), formats),
        type=kind_of,
        kind=next((kind for kind, words in _KINDS if words.search(kind_of)), None),
        source=cell("source"),
        fund=cell("fund"),
        symbol="" if symbol in {"-", "--", "N/A", "NA"} else symbol,
        shares=Decimal(0),
        price=None,
        amount=None,
        stated_shares=None,
        wrong=None,
    )
    figures: dict[str, Decimal | None] = {}
    # What each column of the database keeps. More than that is not a figure from a statement.
    for name, places in (("shares", 8), ("price", 6), ("amount", 4)):
        try:
            value = parse_optional_money(cell(name))
        except ValueError:
            value = None
            row.wrong = _unreadable(name, cell(name))
        if value is not None and value != round(value, places):
            row.wrong = _unreadable(name, cell(name))
        figures[name] = value
    row.stated_shares = figures["shares"]
    row.shares = row.stated_shares or Decimal(0)
    row.price = abs(figures["price"]) if figures["price"] else None
    row.amount = figures["amount"]
    return row


def _unreadable(name: str, value: str) -> str:
    return f"not kept: the {name} {quoted(value)} cannot be read as a number"


def _what_it_did(
    row: _Row, fee_apart: bool, paid_in_cash: bool
) -> tuple[_Moved | None, str | None]:
    """What the row did to shares and cash, or why that cannot be said."""
    if not row.shares:
        return _money_alone(row)
    if not row.symbol and not row.fund:
        return None, "not kept: it moves shares and names no fund"
    wrong = _does_not_multiply(row)
    if wrong:
        return None, wrong

    worth = abs(row.amount) if row.amount else None
    shares = row.shares
    back = bool(_GIVEN_BACK.search(row.type))
    if row.kind in ("sale", "withdrawal") or (row.kind == "fee" and not back):
        shares = -abs(shares)
    elif row.kind == "purchase" or row.kind == "fee":
        shares = abs(shares)

    if row.kind == "split":
        return _Moved("split", shares=shares), None
    traded = (
        row.kind in ("sale", "purchase", "exchange")
        or (row.kind == "fee" and fee_apart)
        or (row.kind == "reinvestment" and paid_in_cash)
        or (row.kind is None and row.amount is not None and shares * row.amount < 0)
    )
    if traded:
        if worth is None:
            return None, "not kept: a trade with no amount"
        return _Moved("trade", shares=shares, cash=-worth if shares > 0 else worth), None
    flow = {"fee": "fee", "reinvestment": "income", "income": "income"}.get(row.kind, "put_in")
    return _Moved("in_kind", shares=shares, stated=worth, flow=flow), None


def _money_alone(row: _Row) -> tuple[_Moved | None, str | None]:
    if row.kind in ("split", "reinvestment", "sale", "purchase", "exchange") or (
        row.price and row.kind not in ("income", "fee")
    ):
        return None, _NO_SHARE_COUNT
    amount = row.amount or Decimal(0)
    if row.kind == "fee" and row.price and row.stated_shares is not None:
        # Paid in shares, as the price says, and fewer of them than the file shows. No cash moved,
        # so it is rounded to nothing or it is a hole, like any other row that should move shares.
        return None, _NO_SHARE_COUNT
    if row.kind == "fee":
        given_back = bool(_GIVEN_BACK.search(row.type))
        return _Moved("cash", cash=abs(amount) if given_back else -abs(amount), flow="fee"), None
    if row.kind == "withdrawal":
        return _Moved("cash", cash=-abs(amount), flow="put_in"), None
    return _Moved("cash", cash=amount, flow="income" if row.kind == "income" else "put_in"), None


def _places(shares: Decimal | None) -> int:
    """How many decimals a share count is written with."""
    return max(0, -int(shares.as_tuple().exponent)) if shares is not None else 0


def _rounded_to_zero(row: _Row, places: int) -> bool:
    """Whether the 0 is a real count, of fewer shares than the file's decimals can show.

    Its dollars say so: they are worth no more than half of the last decimal at the row's own price,
    to the cent. An empty count says nothing, and $25.00 of no shares is a misread row.
    """
    if row.stated_shares is None or row.shares or row.price is None or row.amount is None:
        return False
    hidden = (row.price * Decimal(5).scaleb(-places - 1)).quantize(_CENT, ROUND_UP)
    return abs(row.amount) <= max(hidden, _CENT)


def _does_not_multiply(row: _Row) -> str | None:
    """Shares times price nowhere near the amount is a misread column, as in a brokerage history."""
    if not row.price or not row.amount:
        return None
    paid = abs(row.amount)
    if abs(abs(row.shares) * row.price - paid) <= max(Decimal(1), paid * Decimal("0.02")):
        return None
    return f"not kept: {abs(row.shares).normalize():f} at {row.price} does not come to {paid}"


def _movement(row: _Row, moved: _Moved, *, readable: bool) -> ParsedMovement:
    names = moved.kind != "cash" or not readable
    return ParsedMovement(
        trade_date=row.day,
        description=row.description,
        symbol=(row.symbol or None) if names else None,
        security_name=(row.fund or None) if names else None,
        quantity=moved.shares,
        cash=moved.cash,
        stated_value=moved.stated if moved.kind == "in_kind" else None,
        kind=moved.kind,
        readable=readable,
        price=row.price if moved.shares else None,
        pay_date=row.pay_date,
        flow=moved.flow,
    )


def _transaction(
    row: _Row, signed: Decimal, flow: str | None, account_ref: str
) -> ParsedTransaction:
    description = row.description
    return ParsedTransaction(
        transaction_date=row.day,
        description=description,
        merchant=normalize_description(description),
        amount=abs(signed),
        direction=TransactionDirection.CREDIT if signed > 0 else TransactionDirection.DEBIT,
        dedupe_key=dedupe_key(account_ref, row.day, signed, description),
        # Money put in was somebody's already, and a trade stays inside the account.
        is_probable_transfer=flow in (None, "put_in"),
        source_type=row.type or None,
    )
