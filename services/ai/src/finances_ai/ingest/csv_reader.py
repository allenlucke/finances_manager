"""CSV statement parsing.

Descended from ``legacy/app/serverApp/djangofinancesserver/.../reader_chase.py``, which had the
right instinct and the wrong details. Changes worth knowing about:

* The legacy version treated Chase's ``Type == 'Payment'`` as a credit-card payment. In Chase's
  card export, ``Payment`` is genuinely a payment to the card *and* refunds show up as ``Return``,
  both with positive amounts. Both are non-expenses and both must be flagged, or the budget gets
  double-charged (see docs/DOMAIN.md).
* Amounts stay ``Decimal`` and keep their direction rather than being blindly ``abs()``-ed.
* Every row gets a ``dedupe_key`` so re-importing an overlapping statement is a no-op.

Adding a bank means adding one entry to ``_FORMATS``. Do not add branching to the generic parser.

What a row is, and what happens to one that is not
--------------------------------------------------
Real exports carry lines that are not transactions: a metadata preamble, footer prose, a "Date
downloaded" stamp. They used to be recognised by width — anything narrower than half the header
was dropped, silently, and so was a three-field rent line in a nine-column export. Now a row is
judged by whether it carries a date:

* a row with a date in the date column is **always attempted**, however narrow, and a failure is
  reported as a warning with its line number;
* a row that is narrower than the header *and* has no date is footer prose and is skipped;
* a full-width row with an unreadable date is a broken row, and is reported.
"""

from __future__ import annotations

import csv
import io
import re
from dataclasses import dataclass
from datetime import date, datetime
from decimal import Decimal, InvalidOperation
from itertools import pairwise

from finances_ai.ingest.common import (
    CASH_SYMBOLS,
    account_hash,
    clean_symbol,
    decode_text,
    dedupe_key,
    last_four,
    legacy_account_hash,
    normalize_description,
    parse_money,
    parse_optional_money,
)
from finances_ai.models import (
    Coverage,
    ParsedMovement,
    ParsedTransaction,
    ParseResult,
    StatementSummary,
    TransactionDirection,
)

# Re-exported: the helpers moved to ``common`` and callers still import them from here.
__all__ = [
    "CsvFormat",
    "ParserNotFoundError",
    "account_hash",
    "dedupe_key",
    "find_header",
    "normalize_description",
    "parse_csv",
    "registered_formats",
]

# Preamble labels that carry the account NUMBER. Deliberately not a bare "Account": one export
# writes the account's *name* under that label, and taking the last four characters of "Cashback
# Free Checking" produced a mask of "king".
_PREAMBLE_NUMBER_LABELS = ("Account Number", "Account number", "Account No", "Account No.")
_PREAMBLE_NAME_LABELS = ("Account Name", "Account name")

# How far to look for a header before giving up. Metadata preambles are a few lines, never dozens.
_MAX_PREAMBLE_ROWS = 12

_DATE_FORMAT_NAMES = {
    "%m/%d/%Y": "month/day/year",
    "%d/%m/%Y": "day/month/year",
    "%Y-%m-%d": "year-month-day",
}


class ParserNotFoundError(ValueError):
    """Raised when no registered format matches the uploaded file's header row."""


@dataclass(frozen=True)
class CsvFormat:
    name: str
    required_columns: frozenset[str]
    date_column: str
    description_column: str
    # Tried in order. When more than one fits every date in a file and they disagree about what
    # those dates are, the first wins and the file gets a warning saying so — see
    # _resolve_date_formats.
    date_formats: tuple[str, ...]
    # One signed amount column, OR a separate debit/credit pair — banks do both. Exactly one of
    # these arrangements must be configured.
    amount_column: str | None = None
    debit_column: str | None = None
    credit_column: str | None = None
    posted_date_column: str | None = None
    memo_column: str | None = None
    # The institution's own transaction id, when the export carries one. Better than a hash: it
    # survives a description being reworded.
    external_id_column: str | None = None
    # A running balance. The last row's value is the closing balance, which turns the file into a
    # reconciliation checkpoint.
    balance_column: str | None = None
    # Exports covering several accounts carry the account on each row.
    account_number_column: str | None = None
    type_column: str | None = None
    # Row types that mean money moved between the user's own accounts — a card payment.
    transfer_types: frozenset[str] = frozenset()
    # Row types that mean a purchase was reversed. Not a transfer: it must stay categorizable.
    refund_types: frozenset[str] = frozenset()
    # For exports whose type field is free text rather than a short enum — a brokerage writes
    # "YOU BOUGHT ... (Cash)", not "Buy" — matched case-insensitively against the type column.
    non_expense_patterns: tuple[str, ...] = ()
    # Income by the institution's own words, whatever else the text happens to contain. Checked
    # before non_expense_patterns.
    income_patterns: tuple[str, ...] = ()
    # Rows whose "amount" is a valuation and not money: left out, counted, and said out loud.
    paper_patterns: tuple[str, ...] = ()
    # The same, but only when the row also moves shares: a split is paid in stock.
    paid_in_shares_patterns: tuple[str, ...] = ()
    # A share count makes the file a history of holdings as well: each row that moved shares or
    # cash is also reported as a movement.
    quantity_column: str | None = None
    symbol_column: str | None = None
    security_name_column: str | None = None
    price_column: str | None = None
    cost_columns: tuple[str, ...] = ()
    # Some exports put outflows as negative, some as positive in a separate column.
    negative_is_debit: bool = True
    # "." for banks that write 1,234.56 and "," for banks that write 1.234,56. Every registered
    # format is American so far; the field exists so the next one is a one-line change rather than
    # a hundredfold error in every amount.
    decimal_separator: str = "."


_FORMATS: tuple[CsvFormat, ...] = (
    CsvFormat(
        name="chase_card",
        required_columns=frozenset({"Transaction Date", "Description", "Amount"}),
        date_column="Transaction Date",
        posted_date_column="Post Date",
        description_column="Description",
        amount_column="Amount",
        date_formats=("%m/%d/%Y", "%Y-%m-%d"),
        type_column="Type",
        transfer_types=frozenset({"Payment"}),
        refund_types=frozenset({"Return", "Adjustment"}),
    ),
    CsvFormat(
        # Community America Credit Union. Two things make this shape distinct: the amount is split
        # across separate debit and credit columns rather than one signed field, and the file opens
        # with metadata lines before the header row.
        name="cacu",
        required_columns=frozenset({"Date", "Description", "Amount Debit", "Amount Credit"}),
        date_column="Date",
        description_column="Description",
        debit_column="Amount Debit",
        credit_column="Amount Credit",
        memo_column="Memo",
        external_id_column="Transaction Number",
        balance_column="Balance",
        date_formats=("%m/%d/%Y", "%Y-%m-%d"),
    ),
    CsvFormat(
        # Fidelity "Accounts History". Worth knowing before reading further: a brokerage history
        # contains no spending. Every row is cash moving in or out, or an investment action — so
        # essentially all of it is non-expense, and importing it naively would inflate the budget
        # by the entire amount being invested.
        name="fidelity_history",
        required_columns=frozenset({"Run Date", "Action", "Amount", "Account Number"}),
        date_column="Run Date",
        # "Action" carries the real text. The "Description" column reads "No Description" on every
        # cash movement, which is why it is not used here.
        description_column="Action",
        amount_column="Amount",
        posted_date_column="Settlement Date",
        account_number_column="Account Number",
        type_column="Action",
        non_expense_patterns=(
            r"ELECTRONIC\s+FUNDS\s+TRANSFER",
            r"WIRE\s+TRANSFER",
            r"\bTRANSFER(RED)?\b",
            r"^YOU\s+(BOUGHT|SOLD)",
            r"\bEXCHANGE",
            r"\bREINVEST",
            r"\bJOURNAL",
        ),
        # "DIVIDEND RECEIVED EXXON ... COM EXCHANGED FOR CUSIP" is a dividend, not an exchange.
        income_patterns=(r"^DIVIDEND\s+RECEIVED\b", r"^(LONG|SHORT)-TERM\s+CAP\s+GAIN\b"),
        # A 401(k) lists what each trade gained on paper beside the trade itself.
        paper_patterns=(r"^REALIZED\s+GAIN/LOSS\b",),
        # The 2024 NVIDIA split arrived as a DISTRIBUTION with a dollar figure and no cash.
        paid_in_shares_patterns=(r"^DISTRIBUTION\b",),
        quantity_column="Quantity",
        symbol_column="Symbol",
        security_name_column="Description",
        price_column="Price",
        cost_columns=("Commission", "Fees", "Accrued Interest"),
        date_formats=("%m/%d/%Y", "%Y-%m-%d"),
    ),
    CsvFormat(
        # American Express. Its columns are a superset of the generic shape, so it is registered
        # ahead of `generic` — and it has to be, because Amex writes the sign the other way round:
        # a charge is positive and a payment negative. Read by the generic rule every purchase
        # became a credit and every payment a debit, with no warning and no running balance to
        # catch it. (Card Member and Account # are what make the header recognisable; neither is
        # an account number the importer can link by, and neither is echoed in `raw`.)
        name="amex_card",
        required_columns=frozenset({"Date", "Description", "Card Member", "Account #", "Amount"}),
        date_column="Date",
        description_column="Description",
        amount_column="Amount",
        date_formats=("%m/%d/%Y", "%Y-%m-%d"),
        negative_is_debit=False,
    ),
    CsvFormat(
        name="generic",
        required_columns=frozenset({"Date", "Description", "Amount"}),
        date_column="Date",
        description_column="Description",
        amount_column="Amount",
        date_formats=("%m/%d/%Y", "%Y-%m-%d", "%d/%m/%Y"),
    ),
)


def registered_formats() -> list[str]:
    return [fmt.name for fmt in _FORMATS]


def find_header(rows: list[list[str]]) -> tuple[int, CsvFormat, dict[str, str]]:
    """Locate the header row, skipping any metadata the bank puts above it.

    Several exports open with lines like ``"Account Name : Cashback Free Checking"`` before the
    real header. A reader that assumes row one is the header sees a single nonsense column and
    rejects the whole file — so the header is searched for, and the lines above it are kept: they
    carry the account and the statement date range, which nothing else in the file does.
    """
    preamble: dict[str, str] = {}

    for index, row in enumerate(rows[:_MAX_PREAMBLE_ROWS]):
        present = {cell.strip() for cell in row if cell and cell.strip()}
        for fmt in _FORMATS:
            if fmt.required_columns <= present:
                return index, fmt, preamble

        # Not a header. Keep anything shaped like "Key : Value" for the statement summary.
        for cell in row:
            if cell and " : " in cell:
                key, _, value = cell.partition(" : ")
                preamble[key.strip().strip('"')] = value.strip().strip('"')

    raise ParserNotFoundError(
        "No parser matches this file. Known formats: " + ", ".join(registered_formats())
    )


def parse_csv(content: str | bytes, account_ref: str = "unknown") -> ParseResult:
    """Parse a CSV statement export into normalized transactions."""
    warnings: list[str] = []
    if isinstance(content, bytes):
        content, encoding_note = decode_text(content)
        if encoding_note:
            warnings.append(encoding_note)

    try:
        # strict: a quote that never closes is an error, not a field. Python's default swallows
        # everything to the end of the file into one cell, so one broken row silently ate every
        # row after it — and the row it landed on was reported as "Empty amount".
        rows = list(csv.reader(io.StringIO(content), strict=True))
    except csv.Error as exc:
        # A field longer than the reader's limit, or a quote that never closes. Not a row-level
        # problem: the reader cannot say where the next row begins, so nothing after it is safe.
        raise ParserNotFoundError(f"Not readable as CSV: {exc}") from exc
    if not rows:
        raise ParserNotFoundError("File is empty")

    header_index, fmt, preamble = find_header(rows)

    # Some exports name their account once, in the metadata above the header, rather than on every
    # row. Read it: it is what lets the importing side say "this file is your Cashback Free
    # Checking ending 8901" instead of asking a person to know that and type it in.
    file_account = _account_from_preamble(preamble)
    # Header cells are stripped: at least one bank ships a trailing-space column name ("Fees  "),
    # which otherwise never matches anything that looks it up.
    header = [cell.strip() for cell in rows[header_index]]
    date_index = header.index(fmt.date_column)

    body = [
        (header_index + offset + 2, values)
        for offset, values in enumerate(rows[header_index + 1 :])
        if any(cell.strip() for cell in values)
    ]

    # Decided once for the file, not once per row: a row-by-row first-fit reads 03/04 as March 4
    # and 25/04 as April 25 in the same file without noticing that it just changed its mind.
    date_formats, date_note = _resolve_date_formats(
        [values[date_index] for _, values in body if len(values) > date_index],
        fmt.date_formats,
    )
    if date_note:
        warnings.append(date_note)

    transactions: list[ParsedTransaction] = []
    movements: list[ParsedMovement] = []
    # One entry per mapped row, in file order: (date, running balance after this row or None when
    # the file gave none readable, this row's signed movement). The balances decide which end of
    # the file is newest; the movements let a row with no readable balance be walked through
    # rather than guessed around — see _checkpoint_balances.
    balances: list[tuple[date, Decimal | None, Decimal]] = []

    paper_rows = 0
    dated_rows: list[dict[str, str]] = []
    for line_number, values in body:
        row = dict(zip(header, values, strict=False))
        if (
            len(values) < len(header)
            and _try_any(row.get(fmt.date_column, ""), fmt.date_formats) is None
        ):
            # Narrower than the header and no date: footer prose, a download stamp, a note.
            continue
        dated_rows.append(row)

        if _is_gain_on_paper(row, fmt):
            paper_rows += 1
            continue

        if fmt.quantity_column:
            no_cash = _moves_shares_and_no_cash(row, fmt)
            try:
                movement, note = _map_movement(row, fmt, date_formats)
            except ValueError as exc:
                # The attempt at a transaction below says the same of any other row.
                if no_cash:
                    warnings.append(f"line {line_number}: {exc}")
                    continue
            else:
                if movement:
                    movements.append(movement)
                if note:
                    warnings.append(f"line {line_number}: {note}")
                if no_cash:
                    paper_rows += 1
                    continue

        try:
            transactions.append(_map_row(row, fmt, account_ref, file_account, date_formats))
        except (ValueError, KeyError, InvalidOperation) as exc:
            # ValueError covers our own messages and pydantic's; KeyError a column the row lacks
            # that the mapper did not think to .get(); InvalidOperation a Decimal that slipped past
            # the money parser. One bad row costs one warning, never the file.
            warnings.append(f"line {line_number}: {exc}")
            continue

        if fmt.balance_column:
            try:
                running = parse_optional_money(
                    row.get(fmt.balance_column), decimal_separator=fmt.decimal_separator
                )
            except ValueError as exc:
                # The transaction stands; only the checkpoint loses a data point. Said out loud
                # because a reconciliation that quietly ignores a row is a reconciliation that
                # cannot be trusted.
                warnings.append(f"line {line_number}: balance ignored: {exc}")
                running = None
            latest = transactions[-1]
            signed = (
                latest.amount if latest.direction == TransactionDirection.CREDIT else -latest.amount
            )
            balances.append((latest.transaction_date, running, signed))

    if paper_rows:
        warnings.append(
            f"{paper_rows} row{'s' if paper_rows != 1 else ''} left out of the ledger: a stock "
            "split, shares moved without cash, or a gain on paper."
        )

    if fmt.name == "generic":
        note = _sign_convention_note(transactions)
        if note:
            warnings.append(note)

    return ParseResult(
        source_format=fmt.name,
        transactions=transactions,
        warnings=warnings,
        statement=_statement_summary(preamble, transactions, balances, warnings),
        movements=movements,
        account_mask=_only_account(transactions, movements),
        covers=_coverage(
            preamble, [row.get(fmt.date_column) or "" for row in dated_rows], date_formats
        )
        if fmt.quantity_column
        else None,
    )


def _only_account(
    transactions: list[ParsedTransaction], movements: list[ParsedMovement]
) -> str | None:
    """The last four of the one account the file names, or None when it names none or several."""
    named = {row.account_key: row.account_mask for row in (*transactions, *movements)}
    if len(named) != 1:
        return None
    return last_four(next(iter(named.values())) or "")


def _stated_range(preamble: dict[str, str]) -> tuple[date | None, date | None]:
    first, dash, second = (preamble.get("Date Range") or "").partition("-")
    return (_try_date(first.strip()), _try_date(second.strip())) if dash else (None, None)


def _coverage(
    preamble: dict[str, str], values: list[str], formats: tuple[str, ...]
) -> Coverage | None:
    """The days a history speaks for: its own range when it gives one, or its first and last rows.

    Every row with a date counts, one that could not be read too: the file still had that day.
    """
    days = [day for value in values if (day := _try_any(value, formats)) is not None]
    start, end = _stated_range(preamble)
    if start and end and start <= end:
        return Coverage(first_day=min([start, *days]), last_day=max([end, *days]), stated=True)
    return Coverage(first_day=min(days), last_day=max(days), stated=False) if days else None


def _sign_convention_note(transactions: list[ParsedTransaction]) -> str | None:
    """Say so when a file read by the generic rule looks like it uses the opposite sign.

    The generic format has to assume something, and "negative is money out" is right for every
    bank export seen so far. A card issuer that writes charges positive (Amex does; see its own
    format above) would have every row inverted with nothing to show it — the balance drifts the
    wrong way and every spending total is a deposit. A month of ordinary spending is mostly money
    out, so a file that is mostly credits is worth a sentence.
    """
    if len(transactions) < 3:
        return None
    credits = sum(1 for t in transactions if t.direction == TransactionDirection.CREDIT)
    if credits * 10 < len(transactions) * 7:
        return None
    return (
        f"{credits} of {len(transactions)} rows read as money in. This file was read with the "
        "generic rule, which takes a negative amount as money out; if it is a card export that "
        "writes charges as positive, every direction is inverted. Check one purchase in the "
        "ledger before trusting the import."
    )


def _resolve_date_formats(
    values: list[str], formats: tuple[str, ...]
) -> tuple[tuple[str, ...], str | None]:
    """Pick the one date format that fits the whole file, and say when that choice was a guess.

    ``03/04/2026`` is March 4th in one country and April 3rd in another, and a format list that
    offers both — ``generic`` does — used to pick per row, first fit wins, with no warning. Now the
    candidates are the formats that parse *every* date in the file. One candidate: use it, and only
    it, so a stray row cannot be read differently from its neighbours. Several that agree on every
    value: no ambiguity, use the first. Several that disagree: the first still wins, because a
    month-first default is right for every bank registered here, but the file is flagged so the
    person can check one date against the bank's site. None: the file mixes formats or is broken;
    fall back to per-row first-fit and say so.

    Only values that at least one format can read take part, so footer prose does not vote.
    """
    if len(formats) < 2:
        return formats, None

    readable = [value for value in values if _try_any(value, formats) is not None]
    if not readable:
        return formats, None

    candidates = [
        fmt for fmt in formats if all(_try_strptime(value, fmt) is not None for value in readable)
    ]
    if not candidates:
        return formats, (
            "Dates in this file do not all fit one format; each row was read with the first format "
            "that fits it. Check the dates before trusting the import."
        )

    chosen = candidates[0]
    if len(candidates) > 1:
        differing = [
            value
            for value in readable
            if len({_try_strptime(value, fmt) for fmt in candidates}) > 1
        ]
        if differing:
            return (chosen,), (
                f"{len(differing)} dates such as {differing[0].strip()!r} could be read as either "
                f"month/day or day/month; read as {_DATE_FORMAT_NAMES.get(chosen, chosen)}. "
                "Check one against the bank's site."
            )
    return (chosen,), None


def _try_strptime(value: str, fmt: str) -> date | None:
    try:
        return datetime.strptime(value.strip(), fmt).date()
    except ValueError:
        return None


def _try_any(value: str, formats: tuple[str, ...]) -> date | None:
    for fmt in formats:
        parsed = _try_strptime(value, fmt)
        if parsed is not None:
            return parsed
    return None


def _parse_date(value: str, formats: tuple[str, ...]) -> date:
    parsed = _try_any(value, formats)
    if parsed is None:
        raise ValueError(f"Unrecognized date {value!r} (tried {', '.join(formats)})")
    return parsed


def _statement_summary(
    preamble: dict[str, str],
    transactions: list[ParsedTransaction],
    balances: list[tuple[date, Decimal | None, Decimal]],
    warnings: list[str],
) -> StatementSummary | None:
    """Build a reconciliation checkpoint when the file carries enough to support one.

    Most CSV exports carry nothing. Those that do — a stated date range, or a running balance —
    give the ledger something to prove itself against, which is the whole point of the checkpoint.
    """
    start, end = _stated_range(preamble)

    if start is None and transactions:
        start = min(t.transaction_date for t in transactions)
    if end is None and transactions:
        end = max(t.transaction_date for t in transactions)

    closing, opening = _checkpoint_balances(balances, warnings)

    if start is None and end is None and closing is None:
        return None
    return StatementSummary(
        period_start=start, period_end=end, opening_balance=opening, closing_balance=closing
    )


def _checkpoint_balances(
    rows: list[tuple[date, Decimal | None, Decimal]], warnings: list[str]
) -> tuple[Decimal | None, Decimal | None]:
    """The closing and opening balance a running-balance column implies.

    WHICH END OF THE FILE IS NEWEST is decided by the balances themselves, never by the dates
    alone. Under either ordering, each readable balance implies one balance-before-everything —
    walk that row's own movement and every older row's movement back off it — and the ordering
    under which every readable balance implies the *same* figure is the file's. That figure is the
    opening balance; the closing balance is the opening plus every movement in the file. A row
    whose balance was blank or unreadable is walked through by its movement rather than guessed
    around, so a gap on the newest or oldest row does not shift the checkpoint by that amount.

    The previous version compared the first and last dates. A one-day export — every row the same
    date — read as oldest-first whichever way it was written, so a newest-first file stored the
    oldest balance as its closing balance and the same figure as its opening. No warning, and
    because a statement is unique per period and nothing deletes one, no way to correct it.

    When the balances do not settle the order (a row that failed to parse leaves a hole the
    movements cannot bridge; a single readable balance on a same-day file), the dates decide, and a
    tie at either end leaves that end empty and says so. A checkpoint that might be wrong is worse
    than none: reconciliation would accuse a correct ledger.
    """
    known = [(index, balance) for index, (_, balance, _) in enumerate(rows) if balance is not None]
    if not known:
        return None, None

    movements = [movement for _, _, movement in rows]
    total = sum(movements, Decimal(0))

    def opening_if(newest_first: bool) -> Decimal | None:
        implied = set()
        for index, balance in known:
            behind = movements[index:] if newest_first else movements[: index + 1]
            implied.add(balance - sum(behind, Decimal(0)))
        return implied.pop() if len(implied) == 1 else None

    candidates = {
        order: opening
        for order, opening in (
            ("newest_first", opening_if(True)),
            ("oldest_first", opening_if(False)),
        )
        if opening is not None
    }
    distinct = set(candidates.values())
    if len(distinct) == 1:
        opening = distinct.pop()
        return opening + total, opening

    dates = [row_date for row_date, _, _ in rows]
    if len(distinct) == 2:
        # Both orderings are internally consistent — one readable balance among several rows —
        # so the balances cannot say which way the file runs. Strictly ordered dates can.
        if all(a > b for a, b in pairwise(dates)):
            opening = candidates["newest_first"]
            return opening + total, opening
        if all(a < b for a, b in pairwise(dates)):
            opening = candidates["oldest_first"]
            return opening + total, opening

    # The chain does not add up in either direction, or nothing breaks the tie. The readable
    # balance on the unique newest-dated row is still the bank's own closing figure; the one on
    # the unique oldest-dated row, less that row's movement, is still the opening. Anything less
    # certain than that is left empty.
    newest = [index for index, row_date in enumerate(dates) if row_date == max(dates)]
    oldest = [index for index, row_date in enumerate(dates) if row_date == min(dates)]
    closing = rows[newest[0]][1] if len(newest) == 1 else None
    opening = None
    if len(oldest) == 1 and rows[oldest[0]][1] is not None:
        opening = rows[oldest[0]][1] - rows[oldest[0]][2]

    missing = [
        name for name, value in (("closing", closing), ("opening", opening)) if value is None
    ]
    if missing:
        warnings.append(
            "The running balances in this file do not add up from row to row, and the dates do "
            f"not say which row is newest, so no {' or '.join(missing)} balance was recorded. "
            "The transactions were imported; reconciling this period needs a statement whose "
            "balances add up."
        )
    return closing, opening


def _try_date(value: str) -> date | None:
    return _try_any(value, ("%m/%d/%Y", "%Y-%m-%d", "%m/%d/%y"))


def _account_from_preamble(
    preamble: dict[str, str],
) -> tuple[str, str, str | None, str] | None:
    """The account this whole file belongs to, when the metadata names one.

    Returns (mask, key, name, legacy_key). The full number is used to derive the keys and then
    dropped — it is never returned (docs/SECURITY.md).
    """
    number = ""
    for label in _PREAMBLE_NUMBER_LABELS:
        if preamble.get(label):
            number = preamble[label].strip()
            break
    if not number:
        return None

    name = None
    for label in _PREAMBLE_NAME_LABELS:
        if preamble.get(label):
            name = preamble[label].strip()
            break
    return number[-4:], account_hash(number), name, legacy_account_hash(number)


def _map_row(
    row: dict[str, str],
    fmt: CsvFormat,
    account_ref: str,
    file_account: tuple[str, str, str | None, str] | None,
    date_formats: tuple[str, ...],
) -> ParsedTransaction:
    raw_amount = _row_amount(row, fmt)
    txn_date = _parse_date(row.get(fmt.date_column) or "", date_formats)
    description = (row.get(fmt.description_column) or "").strip()
    if not description and fmt.memo_column:
        # Some rows carry only a memo. An empty description would make the row unidentifiable in
        # the review queue and would weaken its dedupe key.
        description = (row.get(fmt.memo_column) or "").strip()
    if not description:
        raise ValueError("Row has no description")

    # The merchant string is built from the description AND the memo where both exist, because in
    # at least one real export the description is a generic transaction type — "Point Of Sale
    # Withdrawal" — and the actual merchant only appears in the memo. Categorizing on the
    # description alone leaves those rows permanently unidentifiable; in a real file it was 8 of 40.
    merchant_source = description
    if fmt.memo_column:
        memo = (row.get(fmt.memo_column) or "").strip()
        if memo and memo.upper() not in description.upper():
            merchant_source = f"{description} {memo}"

    posted: date | None = None
    if fmt.posted_date_column and row.get(fmt.posted_date_column):
        # Lenient on purpose: the posted date is informational, and the same file-level format
        # applies to it as to the transaction date.
        posted = _try_any(row[fmt.posted_date_column], date_formats)

    is_outflow = raw_amount < 0 if fmt.negative_is_debit else raw_amount > 0
    direction = TransactionDirection.DEBIT if is_outflow else TransactionDirection.CREDIT

    # The file's own row type, when it has one. Chase marks card payments as "Payment" and refunds
    # as "Return"; both are non-expenses. This is a stronger signal than any description pattern.
    row_type = row.get(fmt.type_column) if fmt.type_column else None

    external_id = None
    if fmt.external_id_column:
        external_id = (row.get(fmt.external_id_column) or "").strip() or None

    # A file covering several accounts must say which one each row belongs to, or the importer has
    # to guess — and a wrong guess files someone's brokerage activity against their checking.
    account_mask = None
    account_key = None
    account_name = None
    legacy_key = None
    row_account = (
        (row.get(fmt.account_number_column) or "").strip() if fmt.account_number_column else ""
    )
    if row_account:
        account_mask = row_account[-4:]
        account_key = account_hash(row_account)
        legacy_key = legacy_account_hash(row_account)
        # Fidelity's per-row "Account" column is the account's nickname, beside its number.
        account_name = (row.get("Account") or "").strip() or None
    elif file_account:
        # A single-account file, identified once in its own metadata.
        account_mask, account_key, account_name, legacy_key = file_account

    return ParsedTransaction(
        transaction_date=txn_date,
        posted_date=posted,
        description=description,
        merchant=normalize_description(merchant_source),
        amount=abs(raw_amount),
        direction=direction,
        external_id=external_id,
        # Scoped to the row's own account when the file names one, so identical activity in two
        # accounts on the same day does not collide into a single row.
        dedupe_key=dedupe_key(
            account_key or account_ref, txn_date, raw_amount, description, external_id
        ),
        account_mask=account_mask,
        account_key=account_key,
        legacy_account_key=legacy_key,
        account_name=account_name,
        is_probable_transfer=looks_like_transfer(row_type, fmt),
        is_probable_refund=looks_like_refund(row_type, fmt),
        source_type=(row_type or "").strip() or None,
    )


def _row_amount(row: dict[str, str], fmt: CsvFormat) -> Decimal:
    """The row's signed amount, however this bank chose to express it.

    Two arrangements exist in the wild: one signed column, or a debit/credit pair with the value in
    whichever applies. The pair needs care — a debit is already written negative in at least one
    real export, so negating it unconditionally would turn every payment into a deposit.
    """
    separator = fmt.decimal_separator
    if fmt.amount_column:
        value = row.get(fmt.amount_column)
        if value is None or not value.strip():
            raise ValueError("Empty amount")
        return parse_money(value, decimal_separator=separator)

    debit = parse_optional_money(row.get(fmt.debit_column or ""), decimal_separator=separator)
    credit = parse_optional_money(row.get(fmt.credit_column or ""), decimal_separator=separator)

    if debit is not None and credit is not None:
        raise ValueError("Row has both a debit and a credit amount")
    if debit is not None:
        # Taken as written when already signed; negated only when the bank omits the sign.
        return debit if debit < 0 else -debit
    if credit is not None:
        # Also taken as written. A negative figure in the credit column is a reversed deposit —
        # money leaving — and abs() used to turn it into a deposit of the same size.
        return credit
    raise ValueError("Row has neither a debit nor a credit amount")


def _is_gain_on_paper(row: dict[str, str], fmt: CsvFormat) -> bool:
    """Whether the row states a value and moves nothing. Importing one invents money."""
    return _says(row, fmt, fmt.paper_patterns)


def _says(row: dict[str, str], fmt: CsvFormat, patterns: tuple[str, ...]) -> bool:
    action = (row.get(fmt.type_column or "") or "").strip()
    return any(re.search(pattern, action, re.IGNORECASE) for pattern in patterns)


def _moves_shares_and_no_cash(row: dict[str, str], fmt: CsvFormat) -> bool:
    """A split, or shares that came or went without a dollar figure. Never a transaction."""
    try:
        shares = parse_optional_money(row.get(fmt.quantity_column or ""))
    except ValueError:
        return False
    no_amount = not (row.get(fmt.amount_column or "") or "").strip()
    return bool(shares) and (no_amount or _says(row, fmt, fmt.paid_in_shares_patterns))


_MONEY_FUND = re.compile(r"^[A-Z]{3}XX$")
_SPLIT = re.compile(r"\bSPLIT\b", re.IGNORECASE)
_BOUGHT = re.compile(r"^YOU\s+BOUGHT\b", re.IGNORECASE)
_SOLD = re.compile(r"^YOU\s+SOLD\b", re.IGNORECASE)


def _map_movement(
    row: dict[str, str], fmt: CsvFormat, date_formats: tuple[str, ...]
) -> tuple[ParsedMovement | None, str | None]:
    """What the row did to shares and cash, and a note when its figures make no sense.

    Shares and cash move opposite ways in a trade: a purchase brings shares in and takes cash out,
    and a reinvested dividend is a purchase. When both move the same way, no cash moved and the
    dollar figure is what the file thinks the shares are worth: a split, a transfer in kind, or a
    contribution that a retirement plan put straight into a fund.

    A row that moved something nobody can read is still returned, marked unreadable, because what
    was held before it is then unknown. None when nothing moved. Raises when there is no date.
    """
    trade_date = _parse_date(row.get(fmt.date_column) or "", date_formats)
    number = (row.get(fmt.account_number_column or "") or "").strip()
    if not number:
        return None, None
    action = (row.get(fmt.description_column) or "").strip()
    symbol = clean_symbol(row.get(fmt.symbol_column or ""))
    name = (row.get(fmt.security_name_column or "") or "").strip()

    note = None
    readable = True
    shares = cash = Decimal(0)
    stated = None
    try:
        # Rounded to what a share count is kept to, far past what any broker reports.
        shares = (parse_optional_money(row.get(fmt.quantity_column or "")) or Decimal(0)).quantize(
            Decimal("0.00000001")
        )
    except ValueError:
        readable = False
        note = f"shares not kept: unreadable quantity {row.get(fmt.quantity_column or '')!r}"
    try:
        cash = parse_optional_money(row.get(fmt.amount_column or "")) or Decimal(0)
    except ValueError:
        # Said by the attempt at a transaction, which reads the same cell.
        readable = False
    if _SOLD.search(action):
        shares = -abs(shares)
    elif _BOUGHT.search(action):
        shares = abs(shares)

    kind = "cash"
    if shares:
        traded = shares * cash < 0
        kind = "trade" if traded else "in_kind"
        if traded:
            note = note or _does_not_multiply(row, fmt, shares, cash)
        elif cash and (_SOLD.search(action) or _BOUGHT.search(action)):
            note = "shares not kept: the shares and the cash move the same way"
        elif _SPLIT.search(action) or _says(row, fmt, fmt.paid_in_shares_patterns):
            kind = "split"
        readable = readable and note is None
        if not traded:
            stated = abs(cash) if cash and kind == "in_kind" and readable else None
            cash = Decimal(0)
    if symbol in CASH_SYMBOLS or _MONEY_FUND.match(symbol):
        # A money market share is a dollar. Buying one with cash changes nothing.
        cash, shares, kind = cash + shares, Decimal(0), "cash"
    if not shares and not cash and readable:
        return None, None

    movement = ParsedMovement(
        trade_date=trade_date,
        description=action,
        symbol=(symbol or None) if kind != "cash" else None,
        security_name=name if name and kind != "cash" and name != "No Description" else None,
        quantity=shares if readable else Decimal(0),
        cash=cash if readable else Decimal(0),
        stated_value=stated if kind == "in_kind" else None,
        kind=kind,
        readable=readable,
        account_mask=number[-4:],
        account_key=account_hash(number),
        legacy_account_key=legacy_account_hash(number),
        account_name=(row.get("Account") or "").strip() or None,
    )
    return movement, note


def _does_not_multiply(
    row: dict[str, str], fmt: CsvFormat, shares: Decimal, cash: Decimal
) -> str | None:
    """A trade whose shares times price is nowhere near its cash has a misread column.

    A bond is priced per hundred and an option contract is for a hundred shares, so those count
    too. The slack is the rounding of a price to the cent, and whatever the trade cost.
    """
    try:
        price = parse_optional_money(row.get(fmt.price_column or ""))
        costs = [parse_optional_money(row.get(column)) for column in fmt.cost_columns]
    except ValueError:
        return None
    if not price:
        return None
    paid = abs(cash)
    slack = max(Decimal(1), paid * Decimal("0.02")) + sum(abs(c) for c in costs if c)
    worth = abs(shares * price)
    if any(abs(worth * scale - paid) <= slack for scale in (1, Decimal("0.01"), 100)):
        return None
    return f"shares not kept: {abs(shares).normalize():f} at {price} does not come to {paid}"


def looks_like_transfer(row_type: str | None, fmt: CsvFormat) -> bool:
    """Whether a source row type marks a payment or transfer rather than a purchase.

    Kept separate from the mapping logic on purpose: this reports what the file *says*, and the API
    decides what it *means*. Surfaced on every row as ``is_probable_transfer``.
    """
    if not row_type or not fmt.type_column:
        return False
    value = row_type.strip()
    if value in fmt.transfer_types:
        return True
    if any(re.search(pattern, value, re.IGNORECASE) for pattern in fmt.income_patterns):
        return False
    return any(re.search(pattern, value, re.IGNORECASE) for pattern in fmt.non_expense_patterns)


def looks_like_refund(row_type: str | None, fmt: CsvFormat) -> bool:
    """Whether a source row type marks a reversed purchase.

    A refund used to be reported as a transfer, and downstream that meant: not spending, never
    categorizable. But a refund IS spending — negative spending — and an $84 grocery refund that
    cannot be booked against Groceries leaves that category overcharged by $84 for good.
    """
    if not row_type or not fmt.type_column:
        return False
    return row_type.strip() in fmt.refund_types
