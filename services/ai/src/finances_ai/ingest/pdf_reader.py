"""PDF statement parsing (D-26).

A PDF has no rows and no columns, only text at places on a page. This reader looks for what every
bank and card statement has in common rather than for any one bank's layout: a transaction is a line
that begins with a date and has an amount on it.

What decides which way the money went
-------------------------------------
In this order, the first that has an answer:

1. the column the amount is printed in ("Withdrawals", "Deposits");
2. the heading the row is under ("Payments and credits", "Purchases");
3. a mark on the figure (a minus, brackets, CR or DR), and then its absence, once other rows in the
   same list have one;
4. the running balance, when it moved by exactly this amount.

A column is judged by position, and position is an estimate. So where the running balance moved by
exactly the row's amount the other way, the bank's own arithmetic wins and a warning says so.

When none of them does, the row is left out and named in a warning with its page and line. It is
never guessed: a deposit read as a purchase is wrong twice over, with nothing on screen to show it.

What proves it
--------------
The opening balance plus every row must come to the closing balance. That is the one check that
covers everything at once (a missed row, a misread sign, a page that would not open), so its answer
is always the first warning, whichever way it came out.
"""

from __future__ import annotations

import re
from collections import Counter
from dataclasses import dataclass, field
from datetime import date
from decimal import Decimal
from itertools import pairwise

from finances_ai.ingest.common import dedupe_key, normalize_description, parse_money
from finances_ai.ingest.csv_reader import _checkpoint_balances
from finances_ai.ingest.pdf_account import account_last_four
from finances_ai.ingest.pdf_dates import (
    DATE,
    Calendar,
    DateText,
    date_text,
    is_range,
    resolve_calendar,
)
from finances_ai.ingest.pdf_text import Line, PdfParseError, read_lines
from finances_ai.models import (
    ParsedTransaction,
    ParseResult,
    StatementSummary,
    TransactionDirection,
)

IN = TransactionDirection.CREDIT
OUT = TransactionDirection.DEBIT

# A figure printed to the cent. Everything on a statement that is money is; a store number, a rate
# and a share count are not. A letter may touch it: a long description set close against the amount
# comes out as "HARDWARE84.31". What it is worth is still ``parse_money``'s to say.
_FIGURE = re.compile(
    r"(?<![\d_.,/$+(\-#])"
    r"(?:[-+(]|(?<=\s\s)-\s)?(?:\$\s*)?-?(?:\d{1,3}(?:,\d{3})+|\d+)?\.\d{2}"
    r"(?:\)|-(?!\w)|\s?(?:CR|DR)\b)?(?![\w%]|[.,]\d)",
    re.IGNORECASE,
)

_BALANCE_LABEL = re.compile(
    r"(?<!average )(?<!daily )(?<!minimum )\b(?:"
    r"(?P<opening>(?:beginning|opening|previous|starting|prior)\s+(?:statement\s+)?balance"
    r"|balance\s+(?:brought\s+)?forward|balance\s+(?:from\s+)?last\s+statement)"
    r"|(?P<closing>(?:ending|closing|new)\s+(?:statement\s+)?balance|balance\s+this\s+statement)"
    r")\b(?!\s+transfer)",
    re.IGNORECASE,
)
# What may stand between "Ending balance" and its figure: leaders, "on" and a date. A sentence that
# happens to mention the balance has other words there.
_LABEL_GAP = re.compile(r"^[\s:.=*]*(?:(?:on|as\s+of)\s)?[\s:.=*]*$", re.IGNORECASE)

_CONTINUED = re.compile(r"[\s(\-–—]*\bcont(?:inued|\.|'d)\)?.*$", re.IGNORECASE)
_PAGE_NOTE = re.compile(r"\bcontinued\s+on\b|\bpage\s+\d+(?:\s+of\s+\d+)?\b", re.IGNORECASE)
_TOTAL = re.compile(r"^\W*(?:sub)?totals?\b|\bbalance\b", re.IGNORECASE)

# The words a heading over a list of transactions is made of. A line with any other word in it is
# not one: "Deposits are insured up to the limit" must not turn what follows into deposits.
_HEADING_WORDS = frozenset(
    re.findall(
        r"\S+",
        """
        and or & other your all new the this period electronic atm pos card cards debit
        credit online mobile automatic automated banking bank bill direct check checks
        cheques paid payment payments deposit deposits withdrawal withdrawals credits debits
        addition additions subtraction subtractions purchase purchases adjustment
        adjustments fee fees service charge charges charged interest earned cash advance
        advances money in out transfer transfers transferred return returns returned refund
        refunds received sent made miscellaneous transaction transactions activity account
        detail details history list posted overdraft item items monthly maintenance foreign
        ach wire wires
        """,
    )
)
_IN_WORDS = re.compile(
    r"\b(?:deposits?|credits?|additions?|received|refunds?|returns?|money in|paid in|"
    r"interest (?:paid|earned))\b"
)
_OUT_WORDS = re.compile(
    r"\b(?:withdrawals?|debits?|subtractions?|purchases?|fees?|charges?|charged|checks|cheques|"
    r"checks? paid|cash advances?|money out|paid out|sent)\b"
)
_KIND_OF_CARD = re.compile(r"\b(?:credit|debit|atm|bank)\s+cards?\b")
_DAILY = re.compile(r"\bdaily\b.*\bbalances?\b|\bbalances?\b.*\b(?:daily|by date)\b", re.IGNORECASE)

_CARD_PAYMENT_DUE = re.compile(
    r"\b(?:minimum\s+(?:payment|amount)|payment\s+due\s+date|minimum\s+due)\b", re.IGNORECASE
)
_CARD_TERMS = re.compile(
    r"\b(?:(?:total\s+)?credit\s+(?:limit|line)|available\s+credit|new\s+balance|cash\s+advances?|"
    r"late\s+payment\s+warning)\b",
    re.IGNORECASE,
)
# A credit on a card that says it is the card being paid, and is not a fee or purchase undone.
_PAYS_THE_CARD = re.compile(r"\b(?:payments?|autopay|pymt)\b", re.IGNORECASE)
_UNDOES = re.compile(r"\b(?:fee|refund|return|revers\w*|adjust\w*)\b", re.IGNORECASE)

# "1201  12/18  60.00", often two or three to a line, in the list of checks.
_CHECK_NUMBER_FIRST = re.compile(
    r"(?<!\S)(?P<number>\d{2,10})\s?[*^]?\s+(?P<when>\d{1,2}[/-]\d{1,2}(?:[/-]\d{2,4})?)"
    r"\s+(?P<figure>\$?\s?[\d,]*\.\d{2})(?!\S)"
)
_CHECK_DATE_FIRST = re.compile(
    r"(?<!\S)(?P<when>\d{1,2}[/-]\d{1,2}(?:[/-]\d{2,4})?)\s+(?P<number>\d{2,10})\s?[*^]?"
    r"\s+(?P<figure>\$?\s?[\d,]*\.\d{2})(?!\S)"
)

# A card network's reference number in a column of its own, ahead of the shop's name.
_REFERENCE = re.compile(r"^(?:\d{10,}|(?=\w*\d)[A-Z0-9]{15,})\s+(?=\S)")

_MAX_CONTINUATIONS = 4
_SOURCE_TYPE_LENGTH = 40  # transaction.source_type


@dataclass(frozen=True)
class Figure:
    start: int
    end: int
    # Where the digits stop. A trailing minus or CR hangs outside the column.
    edge: int
    amount: Decimal
    # "minus", "plus", "cr", "dr" or None.
    mark: str | None


@dataclass
class Section:
    title: str
    direction: TransactionDirection | None = None
    # "Payments" is money in on a card and money out of a checking account.
    payments: bool = False
    checks: bool = False
    daily: bool = False
    used: bool = False
    # The figure on the heading's own line. It is the heading of a list only if the list comes to
    # it; otherwise it was a line of the summary, and says nothing about the rows below.
    states: Decimal | None = None


@dataclass(frozen=True)
class Column:
    role: str  # debit, credit, amount or balance
    start: int
    end: int


@dataclass
class Row:
    line: Line
    dates: list[DateText]
    # The text the figures were found in, and where the words in it begin.
    text: str
    described_at: int
    figures: list[Figure]
    section: Section | None
    # The headings above it on its own page. None when the page has none.
    columns: list[Column] | None
    # The headings of an earlier page, by name only: a position does not carry across pages.
    earlier_roles: tuple[str, ...]
    in_a_list: bool
    # Lines of the description above and below that text.
    lead: list[str] = field(default_factory=list)
    more: list[str] = field(default_factory=list)
    amount: Figure | None = None
    balance_figure: Figure | None = None
    balance: Decimal | None = None
    # Every figure that is not part of the description.
    used: list[Figure] = field(default_factory=list)
    role: str | None = None
    direction: TransactionDirection | None = None
    check: str | None = None
    trouble: str | None = None

    @property
    def description(self) -> str:
        here = _REFERENCE.sub("", _cut(self.text, self.used)[self.described_at :].lstrip())
        return " ".join(" ".join([*self.lead, here, *self.more]).split())

    @property
    def signed(self) -> Decimal | None:
        if self.amount is None or (self.direction is None and self.amount.amount):
            return None
        return self.amount.amount if self.direction == IN else -self.amount.amount


@dataclass
class _Scan:
    """What one pass over the lines found."""

    rows: list[Row] = field(default_factory=list)
    openings: list[Figure] = field(default_factory=list)
    closings: list[Figure] = field(default_factory=list)
    warnings: list[str] = field(default_factory=list)


def parse_pdf(content: bytes, account_ref: str = "unknown") -> ParseResult:
    """Parse a PDF bank or card statement into normalized transactions."""
    lines, notes = read_lines(content)
    is_card = _is_card(lines)
    scan = _scan(lines)
    _place_figures(scan.rows)
    rows = [row for row in scan.rows if row.amount is not None or row.in_a_list]
    if not any(row.amount is not None for row in rows):
        raise PdfParseError(
            "No transactions were found in this PDF. A statement has lines that begin with a date "
            "and have an amount; if this one does, its layout is not one that can be read here."
        )

    calendar, date_note = resolve_calendar(
        [line.text for line in lines],
        [when for row in rows if row.amount for when in row.dates],
    )
    if calendar.period is None and any(
        when.year is None for row in rows if row.amount for when in row.dates
    ):
        raise PdfParseError(
            "The rows in this PDF give a month and a day and no year, and no statement period or "
            "statement date was found to say which year it is. Nothing was read."
        )

    opening = _signed_balances(scan.openings, is_card)
    closing = _signed_balances(scan.closings, is_card)
    turned = _decide_directions(rows, is_card, opening[0] if len(opening) == 1 else None)

    warnings: list[str] = []
    if turned:
        warnings.append(
            f"{turned} {'row stands' if turned == 1 else 'rows stand'} in a place that says one "
            "direction while the running balance moved the other way. The balance was believed."
        )
    kept: list[tuple[Row, ParsedTransaction]] = []
    for row in rows:
        try:
            kept.append((row, _transaction(row, calendar, is_card, account_ref)))
        except ValueError as exc:
            warnings.append(f"{row.line.where}: {exc}")
    if not kept:
        raise PdfParseError(
            f"No row in this PDF could be read, of {len(rows)} found. The first is at "
            + warnings[0]
        )
    kept = _without_repeated_checks(kept, warnings)
    transactions = [transaction for _, transaction in kept]

    outside = sum(not calendar.fits(t.posted_date or t.transaction_date) for t in transactions)
    if outside:
        warnings.append(
            f"{outside} {'row is' if outside == 1 else 'rows are'} dated well outside the "
            "statement's period. Check the dates before trusting the import."
        )

    statement, verdict = _reconcile(kept, calendar, opening, closing, is_card, warnings)
    said = [verdict]
    if is_card:
        said.append(
            "Read as a card statement: the balance is what is owed, and a payment reduces it."
        )
    if date_note:
        said.append(date_note)
    # Above the first row only: below it, an account number is somebody else's in a description.
    first_row = min((row.line.page, row.line.number) for row in rows)
    account, several = account_last_four(
        [line for line in lines if (line.page, line.number) < first_row]
    )
    if several:
        said.append(
            "More than one account number is printed at the top of this PDF, so it was not checked "
            "against the account you chose."
        )
    return ParseResult(
        source_format="pdf",
        transactions=transactions,
        warnings=said + notes + scan.warnings + warnings,
        statement=statement,
        account_mask=account,
    )


# --- Reading the lines -----------------------------------------------------------------------


def _scan(lines: list[Line]) -> _Scan:
    scan = _Scan()
    furniture = _furniture(lines)
    section: Section | None = None
    columns: list[Column] | None = None
    roles: tuple[str, ...] = ()
    heading_line: int | None = None
    page = 0
    listing = False
    # The row a following line may still belong to.
    current: Row | None = None

    for index, line in enumerate(lines):
        if line.page != page:
            page, columns, heading_line, current, listing = line.page, None, None, None, False
        text = line.text
        left = len(text) - len(text.lstrip())
        following = lines[index + 1] if index + 1 < len(lines) else None
        figures = _figures(text)

        if section and section.checks:
            checks = _checks_on(line, section)
            if checks:
                scan.rows.extend(checks)
                section.used, listing, current = True, True, None
                continue

        dated = _leading_dates(text)
        if dated and not is_range(text.strip()):
            dates, rest_at = dated
            rest = text[rest_at:]
            label = _BALANCE_LABEL.match(rest.lstrip())
            if label and _states_only_a_balance(text, rest_at, figures):
                # "12/12 Beginning balance 1,000.00": dated like a row, and nothing moved.
                (scan.openings if label["opening"] else scan.closings).append(figures[-1])
                current = None
                continue
            directed = section is not None and section.direction is not None
            if section and section.daily or not directed and _is_daily_balances(text, figures):
                current = None
                continue
            described_at = rest_at + len(rest) - len(rest.lstrip())
            current = Row(
                line=line,
                dates=dates,
                text=text,
                described_at=described_at,
                figures=[f for f in figures if f.start >= rest_at],
                section=section,
                columns=columns,
                earlier_roles=roles,
                in_a_list=listing or columns is not None or section is not None,
            )
            scan.rows.append(current)
            if current.figures:
                listing = True
                if section:
                    section.used = True
            continue

        if (
            current
            and not line.after_gap
            and _continues(current, line, following, left, figures, furniture)
        ):
            if figures and not current.figures:
                # The amount is on the second line of the description.
                current.lead = [current.description]
                current.more = []
                current.text, current.described_at = text, left
                current.figures, current.columns = figures, columns
                listing = True
                if section:
                    section.used = True
            else:
                current.more.append(text)
            continue

        _note_balances(line, following, figures, scan)
        was_row, current = current, None

        found = _columns_on(text) if not figures else None
        if found is not None:
            if _is_daily_header(text):
                section = Section(title="Daily balances", daily=True)
            elif section and section.daily:
                section = None
            if columns and heading_line == index - 1 and not line.after_gap:
                # A heading printed over two lines: the lower line wins where they overlap.
                found += [c for c in columns if not any(_overlap(c, d) for d in found)]
                found.sort(key=lambda column: column.start)
            columns, heading_line = found, index
            roles = tuple(column.role for column in found)
            continue

        if not figures:
            title = _section_of(text)
            if title is not None:
                if not (section and _plain(section.title) == _plain(title.title)):
                    section = title
                continue
            if (
                section
                and section.used
                and _plain(text) not in furniture
                and not _PAGE_NOTE.search(text)
                and _could_be_a_heading(text)
                and following
                and (_leading_dates(following.text) or _columns_on(following.text))
            ):
                # A heading in words this reader does not know. What was above it no longer holds.
                section = None
            continue

        title = _section_of(_cut(text, figures))
        if title or _TOTAL.search(text.strip()):
            # "Total deposits 1,500.00" ends a list. "Withdrawals 84.31" is either a line of the
            # summary or the next list's heading with its total on it: see Section.states.
            if title and not _TOTAL.search(text.strip()):
                title.states = figures[-1].amount
                section = title
            elif not (section and section.daily):
                section = None
            continue
        alongside = was_row and not line.after_gap and _in_amount_column(was_row, figures)
        listed = section and section.direction and not text[figures[-1].end :].strip()
        if (alongside or listed) and any(figure.amount for figure in figures):
            scan.warnings.append(f"{line.where}: an amount with no date beside it, left out.")
    return scan


def _figures(text: str) -> list[Figure]:
    found = []
    for match in _FIGURE.finditer(text):
        printed = match.group()
        try:
            # "84.31CR": the parser takes the letters as a word of their own.
            amount = parse_money(re.sub(r"(?i)(?<=\d)(?=[CD]R)", " ", printed))
        except ValueError:
            continue
        upper = printed.upper()
        if "CR" in upper:
            mark = "cr"
        elif "DR" in upper:
            mark = "dr"
        elif "-" in printed or "(" in printed:
            mark = "minus"
        else:
            mark = "plus" if "+" in printed else None
        edge = match.start() + max(i for i, ch in enumerate(printed) if ch.isdigit()) + 1
        found.append(Figure(match.start(), match.end(), edge, abs(amount), mark))
    return found


def _cut(text: str, figures: list[Figure]) -> str:
    for figure in sorted(figures, key=lambda f: f.start, reverse=True):
        text = text[: figure.start] + " " + text[figure.end :]
    return text


def _leading_dates(text: str) -> tuple[list[DateText], int] | None:
    """The date a line opens with, a second one beside it, and where they stop."""
    at = len(text) - len(text.lstrip())
    first = DATE.match(text, at)
    if not first:
        return None
    dates, end = [date_text(first)], first.end()
    gap = re.compile(r"\s+").match(text, end)
    second = DATE.match(text, gap.end()) if gap else None
    # A card gives the day of the purchase and the day it posted. They are written the same way,
    # which "12/14  1/2 PRICE BOOKS" is not.
    if second and re.sub(r"\d", "#", second.group()) == re.sub(r"\d", "#", first.group()):
        dates.append(date_text(second))
        end = second.end()
    return dates, end


def _continues(
    row: Row,
    line: Line,
    following: Line | None,
    left: int,
    figures: list[Figure],
    furniture: frozenset[str],
) -> bool:
    """Whether an undated line under a row is more of its description."""
    text = line.text
    if len(row.more) >= _MAX_CONTINUATIONS or left < row.described_at - 1:
        return False
    if _plain(text) in furniture or _PAGE_NOTE.search(text) or _TOTAL.search(text.strip()):
        return False
    if not figures:
        # "DEPOSIT" under a description, at its left edge, is more of it. Set anywhere else, or
        # with column headings under it, it is the next list's heading.
        heads = following is not None and _columns_on(following.text) is not None
        return _section_of(text) is None or left <= row.described_at + 1 and not heads
    # A figure inside the words ("12.00 EUR AT 1.09") is description. One in the amount's own
    # column is another amount, unless the row is still waiting for its first.
    return not row.figures or not _in_amount_column(row, figures)


def _in_amount_column(row: Row, figures: list[Figure]) -> bool:
    return any(abs(a.edge - b.edge) <= 2 for a in figures for b in row.figures)


def _plain(text: str) -> str:
    return re.sub(r"\d", "#", " ".join(text.lower().split()))


def _furniture(lines: list[Line]) -> frozenset[str]:
    """Lines printed at the top or bottom of more than one page: a name, an address, a footer.

    A line straight under a dated one is left out: two purchases at one store have the same second
    line, and it is part of both.
    """
    pages: dict[int, list[str | None]] = {}
    above: Line | None = None
    for line in lines:
        under_a_row = above and not line.after_gap and _leading_dates(above.text)
        pages.setdefault(line.page, []).append(None if under_a_row else _plain(line.text))
        above = line
    seen: Counter[str] = Counter()
    for on_page in pages.values():
        seen.update({text for text in on_page[:8] + on_page[-4:] if text})
    return frozenset(text for text, count in seen.items() if count > 1)


# --- Headings --------------------------------------------------------------------------------


_BALANCE = re.compile(r"\bbalance\b")
_MONEY_OUT = re.compile(
    r"\b(?:withdrawals?|debits?|subtractions?|charges?|money out|paid out|payments?)\b"
)
_MONEY_IN = re.compile(r"\b(?:deposits?|credits?|additions?|money in|paid in)\b")


def _cells(text: str) -> list[tuple[int, int, str]]:
    """The parts of a line that space keeps apart. Headings set so close that one space is all there
    is between them ("Withdrawals Deposits Balance") are taken word by word."""
    cells = []
    for match in re.finditer(r"\S+(?:\s\S+)*", text):
        cell = match.group().lower()
        named = sum(bool(kind.search(cell)) for kind in (_MONEY_OUT, _MONEY_IN, _BALANCE))
        if named > 1 and not re.search(r"[/&]|\b(?:and|or)\b", cell):
            cells += [
                (match.start() + word.start(), match.start() + word.end(), word.group())
                for word in re.finditer(r"\S+", cell)
            ]
        else:
            cells.append((match.start(), match.end(), cell))
    return cells


def _role_of(cell: str) -> str | None:
    """What a column heading says its figures are, or None when it is not a money column."""
    if len(cell.split()) > 4:
        return None
    if _BALANCE.search(cell):
        return "balance"
    if re.search(r"\b(?:date|description|number|no|type|code|days?)\b", cell):
        return None
    out, into = _MONEY_OUT.search(cell), _MONEY_IN.search(cell)
    if out and into:
        # "Payments/Credits" is one column on a card; "Deposits/Withdrawals" is a signed amount.
        return "credit" if out.group().startswith("payment") else "amount"
    if out:
        return "debit"
    if into:
        return "credit"
    return "amount" if re.search(r"\bamount\b", cell) else None


def _columns_on(text: str) -> list[Column] | None:
    """The money columns a heading line names, or None when the line is not a heading."""
    if _leading_dates(text) or _FIGURE.search(text):
        return None
    cells = _cells(text)
    columns = [Column(role, a, b) for a, b, cell in cells if (role := _role_of(cell))]
    words = any(re.search(r"\b(?:date|description|transaction|details)\b", c) for _, _, c in cells)
    if not columns or len(cells) < 2:
        return None
    if words:
        return columns
    if _BALANCE_LABEL.search(text):
        return None  # a summary's labels, with their figures on the line below
    return columns if len(columns) > 1 else None


def _is_daily_header(text: str) -> bool:
    """ "Date  Balance  Date  Balance": a list of balances, in which no money moves."""
    cells = [cell for _, _, cell in _cells(text)]
    roles = {role for cell in cells if (role := _role_of(cell))}
    other = [c for c in cells if not _role_of(c) and not re.search(r"\bdate\b", c)]
    first_money = next((i for i, c in enumerate(cells) if _role_of(c)), len(cells))
    repeats = any(re.search(r"\bdate\b", cell) for cell in cells[first_money:])
    return not other and roles <= {"balance", "amount"} and ("balance" in roles or repeats)


def _states_only_a_balance(text: str, rest_at: int, figures: list[Figure]) -> bool:
    """Whether a dated line is a balance and not a purchase from a shop called New Balance."""
    if not figures:
        return False
    words = _BALANCE_LABEL.sub(" ", _cut(text, figures)[rest_at:], count=1)
    return bool(_LABEL_GAP.match(DATE.sub(" ", words)))


def _is_daily_balances(text: str, figures: list[Figure]) -> bool:
    """ "12/14 915.69  12/15 2,415.69": days and figures and no words, more than once."""
    if len(figures) < 2:
        return False
    left = DATE.sub(" ", _cut(text, figures))
    return not left.strip() and len(list(DATE.finditer(text))) == len(figures)


def _section_of(text: str) -> Section | None:
    """The section a heading opens, or None when the line is not a heading over transactions."""
    title = _CONTINUED.sub("", text).strip(" :*-–—")
    if _DAILY.search(title) and len(title.split()) <= 6:
        return Section(title=title, daily=True)
    words = re.findall(r"[a-z&]+", title.lower())
    if not words or len(words) > 8 or re.search(r"\d|[.;?!]", title):
        return None
    if any(word not in _HEADING_WORDS for word in words):
        return None
    said = _KIND_OF_CARD.sub(" ", " ".join(words))
    into, out = bool(_IN_WORDS.search(said)), bool(_OUT_WORDS.search(said))
    payments = bool(re.search(r"\bpayments?\b", said))
    if re.search(r"\bpurchases?\b", said):
        into = False  # "Purchases and returns": a return there has to be marked to be told apart
    if not (into or out or payments or re.search(r"\b(?:transactions?|activity)\b", said)):
        return None
    return Section(
        title=title,
        direction=None if into == out else IN if into else OUT,
        payments=payments and not into and not out,
        checks=bool(re.search(r"\bche(?:cks?|ques?)\b", said)) and not into,
    )


def _could_be_a_heading(text: str) -> bool:
    words = text.lower().split()
    return len(words) <= 6 and "date" not in words and not re.search(r"\d", text)


def _note_balances(line: Line, following: Line | None, figures: list[Figure], scan: _Scan) -> None:
    """Keep the opening and closing balance a line states, in figures beside or below the words."""
    labels = list(_BALANCE_LABEL.finditer(line.text))
    if not labels:
        return
    if not figures:
        cells = _cells(line.text)
        below = _figures(following.text) if following and not _leading_dates(following.text) else []
        if len(cells) < 2 or len(cells) != len(below):
            return
        for (_, _, cell), figure in zip(cells, below, strict=True):
            label = _BALANCE_LABEL.search(cell)
            if label:
                (scan.openings if label["opening"] else scan.closings).append(figure)
        return
    for label in labels:
        figure = next((f for f in figures if f.start >= label.end()), None)
        if figure is None:
            continue
        if _LABEL_GAP.match(DATE.sub(" ", line.text[label.end() : figure.start])):
            (scan.openings if label["opening"] else scan.closings).append(figure)


def _checks_on(line: Line, section: Section) -> list[Row]:
    """The checks on one line of a list of them, when the line holds nothing else."""
    for shape in (_CHECK_NUMBER_FIRST, _CHECK_DATE_FIRST):
        found = list(shape.finditer(line.text))
        if not found or shape.sub("", line.text).strip(" *^"):
            continue
        rows = []
        for match in found:
            when = DATE.fullmatch(match["when"])
            figures = _figures(" " + match["figure"].strip())
            if not when or len(figures) != 1:
                return []
            rows.append(
                Row(
                    line=line,
                    dates=[date_text(when)],
                    text="",
                    described_at=0,
                    figures=figures,
                    section=section,
                    columns=None,
                    earlier_roles=(),
                    in_a_list=True,
                    lead=[f"Check {match['number']}"],
                    amount=figures[0],
                    check=match["number"],
                )
            )
        return rows
    return []


# --- Which figure is which -------------------------------------------------------------------


def _overlap(a: Column | Figure, b: Column | Figure) -> bool:
    return a.start < b.end and b.start < a.end


def _column_of(figure: Figure, columns: list[Column]) -> Column | None:
    """The column a figure stands in, or None when it stands clearly in none of them."""

    def distance(column: Column) -> int:
        return min(
            abs(figure.edge - column.end),
            abs(figure.start - column.start),
            abs((figure.start + figure.edge) - (column.start + column.end)) // 2,
        )

    under = [column for column in columns if _overlap(figure, column)]
    if len(under) == 1:
        return under[0]
    ranked = sorted(columns, key=distance)
    nearest = distance(ranked[0])
    if nearest > 8 or len(ranked) > 1 and distance(ranked[1]) <= 2 * nearest:
        return None
    return ranked[0]


def _trailing(row: Row) -> list[Figure]:
    """The figures at the end of the line, with nothing but space between them."""
    trailing: list[Figure] = []
    end = len(row.text)
    for figure in reversed(row.figures):
        if row.text[figure.end : end].strip(" *"):
            break
        trailing.insert(0, figure)
        end = figure.start
    if not trailing and row.figures:
        # Some statements print the amount straight after the date and the words last.
        first = row.figures[0]
        if first.start <= row.described_at + 1:
            return [first]
    return trailing


def _place_figures(rows: list[Row]) -> None:
    """Say which figure on each row is the amount and which the running balance."""
    unplaced: dict[int, list[Row]] = {}
    headed: dict[int, list[Row]] = {}
    for row in rows:
        if row.check or not row.figures:
            continue
        if row.columns:
            headed.setdefault(id(row.columns), []).append(row)
        else:
            unplaced.setdefault(row.line.page, []).append(row)
    for under in headed.values():
        _settle_columns(under)
        for row in under:
            _place_by_heading(row)
    for on_page in unplaced.values():
        _place_without_heading(on_page)


def _edges(rows: list[Row], apart: int) -> list[int]:
    """Where the figures at the ends of these rows stop, one place for each column of them."""
    places: list[list[int]] = []
    for edge in sorted(figure.edge for row in rows for figure in _trailing(row)):
        if places and edge - places[-1][-1] <= apart:
            places[-1].append(edge)
        else:
            places.append([edge])
    return [place[-1] for place in places]


def _settle_columns(rows: list[Row]) -> None:
    """Move the headings over the figures when the page has exactly as many columns of each.

    A heading and its figures are different widths of type, and the text estimate can set them a
    few characters apart, enough for a deposit to stand nearer the next heading along.
    """
    columns = rows[0].columns or []
    edges = _edges(rows, apart=4)
    if len(columns) > 1 and len(edges) == len(columns):
        settled = [Column(c.role, e - 4, e) for c, e in zip(columns, edges, strict=True)]
        for row in rows:
            row.columns = settled


def _place_by_heading(row: Row) -> None:
    placed: dict[str, list[Figure]] = {}
    loose: list[Figure] = []
    trailing = _trailing(row)
    for figure in row.figures:
        column = _column_of(figure, row.columns or [])
        if column:
            placed.setdefault(column.role, []).append(figure)
        elif figure in trailing:
            loose.append(figure)
    for role, figures in placed.items():
        if len(figures) > 1:
            # One of them may be part of the description, printed close to the column.
            placed[role] = [f for f in figures if f in trailing] or figures
    row.used = [f for figures in placed.values() for f in figures] + loose
    if any(len(figures) > 1 for figures in placed.values()):
        row.trouble = "two figures under one heading, so the amount is not certain; left out"
        row.amount = row.figures[0]
        return
    if "balance" in placed:
        row.balance_figure = placed["balance"][0]
    moved = [(role, placed[role][0]) for role in ("debit", "credit", "amount") if role in placed]
    nonzero = [(role, figure) for role, figure in moved if figure.amount] or moved[:1]
    if len(nonzero) == 1:
        row.role, row.amount = nonzero[0]
    elif not nonzero and len(loose) == 1:
        row.amount = loose[0]
    elif nonzero or loose:
        row.trouble = "more than one amount on the row, so none is certain; left out"
        row.amount = row.figures[0]


def _place_without_heading(rows: list[Row]) -> None:
    """Rows on a page that does not repeat the headings.

    When the figures stand in as many columns as the last headings named, they are those columns.
    Otherwise a lone figure is the amount, and the second of two is a running balance only if the
    balances really do run.
    """
    trailing = {id(row): _trailing(row) for row in rows}
    roles = rows[0].earlier_roles
    edges = _edges(rows, apart=4)
    if len(roles) > 1 and len(edges) == len(roles):
        for row in rows:
            row.columns = [Column(role, e - 4, e) for role, e in zip(roles, edges, strict=True)]
            _place_by_heading(row)
        return

    pairs = [(row, trailing[id(row)]) for row in rows if len(trailing[id(row)]) == 2]
    runs = [
        abs(_signed(b[1], owed=False) - _signed(a[1], owed=False)) == b[0].amount
        for (_, a), (_, b) in pairwise(pairs)
    ]
    running = "balance" in roles or bool(runs) and sum(runs) * 2 >= len(runs)
    for row in rows:
        row.used = found = trailing[id(row)]
        if len(found) == 1:
            row.amount = found[0]
        elif len(found) == 2 and running:
            row.amount, row.balance_figure = found
        elif found:
            row.amount = found[0]
            row.trouble = (
                f"{len(found)} figures and no headings to say which is the amount; left out"
            )


def _signed(figure: Figure, *, owed: bool) -> Decimal:
    """A printed balance as this project keeps one: negative is owed."""
    if owed:
        # A card prints what is owed as a plain figure, and a balance in the person's favour with
        # a minus or CR.
        return figure.amount if figure.mark in ("minus", "cr") else -figure.amount
    return -figure.amount if figure.mark in ("minus", "dr") else figure.amount


# --- Which way the money went ----------------------------------------------------------------


def _is_card(lines: list[Line]) -> bool:
    text = "\n".join(" ".join(line.text.split()) for line in lines)
    return bool(_CARD_PAYMENT_DUE.search(text) and _CARD_TERMS.search(text))


def _decide_directions(rows: list[Row], is_card: bool, opening: Decimal | None) -> int:
    """Give each row its direction. Returns how many the running balance turned round."""
    _keep_only_real_headings(rows)
    groups: dict[int, list[Row]] = {}
    for row in rows:
        if row.balance_figure:
            row.balance = _signed(row.balance_figure, owed=is_card)
        if row.amount and not row.trouble:
            section = row.section
            tells = section and (section.direction or section.payments)
            groups.setdefault(id(section) if tells else 0, []).append(row)
    for group in groups.values():
        marks = {row.amount.mark for row in group if row.amount and row.role in (None, "amount")}
        for row in group:
            row.direction = _direction(row, marks, is_card)
    return _decide_by_balance(rows, opening)


def _keep_only_real_headings(rows: list[Row]) -> None:
    """Drop a heading that states a total its rows do not come to."""
    under: dict[int, list[Row]] = {}
    for row in rows:
        if row.section and row.section.states is not None:
            under.setdefault(id(row.section), []).append(row)
    for group in under.values():
        come_to = sum((row.amount.amount for row in group if row.amount), Decimal(0))
        if group[0].section and come_to != group[0].section.states:
            for row in group:
                row.section = None


def _direction(row: Row, marks: set[str | None], is_card: bool) -> TransactionDirection | None:
    assert row.amount is not None
    mark = row.amount.mark
    if row.role == "debit":
        # Taken as money out whether or not the bank also writes the minus, as a CSV's is.
        return IN if mark == "cr" else OUT
    if row.role == "credit":
        # A minus in the deposits column is a deposit taken back. On a card it is only the sign.
        return OUT if mark == "dr" or mark == "minus" and not is_card else IN

    section = row.section
    under = section.direction if section else None
    if section and section.payments:
        under = IN if is_card else OUT
    if under is not None:
        if is_card:
            if mark in ("minus", "cr"):
                return IN
            # Every payment but this one is marked, so this one may be a payment taken back.
            return None if under == IN and marks & {"minus", "cr"} else under
        if under == IN:
            return OUT if mark in ("minus", "dr") else IN
        if mark in ("plus", "cr"):
            return IN
        return None if mark is None and marks & {"minus", "dr"} else OUT

    if mark == "cr" or mark == "minus" and is_card:
        return IN
    if mark in ("minus", "dr"):
        return OUT
    if mark == "plus":
        return OUT if is_card else IN
    # No mark, and that itself says something once other rows in the list have one.
    if is_card:
        return OUT if marks & {"minus", "cr"} else None
    if marks & {"minus", "dr"} and not marks & {"cr", "plus"}:
        return IN
    if marks & {"cr", "plus"} and not marks & {"minus", "dr"}:
        return OUT
    return None


def _decide_by_balance(rows: list[Row], opening: Decimal | None) -> int:
    """Settle what is left from the running balance, where it moved by exactly the row's amount.

    The balances also say which end of the list is newest: read the right way round they move by
    the rows' own amounts, and read the wrong way they do not.
    """
    if not any(row.balance is not None for row in rows):
        return 0
    forward, backward = _walk(rows, opening), _walk(rows[::-1], opening)
    if forward.agreeing == backward.agreeing and forward != backward:
        return 0  # nothing says which way the list runs
    best = max(forward, backward, key=lambda walk: walk.agreeing)
    for row, direction in best.settled:
        row.direction = direction
    if len(best.opposed) >= best.agreeing:
        return 0
    for row in best.opposed:
        row.direction = OUT if row.direction == IN else IN
    return len(best.opposed)


@dataclass
class _Walk:
    agreeing: int = 0
    settled: list[tuple[Row, TransactionDirection]] = field(default_factory=list)
    # Rows whose balance moved by their amount, the other way from the one they were given.
    opposed: list[Row] = field(default_factory=list)


def _walk(rows: list[Row], opening: Decimal | None) -> _Walk:
    walk = _Walk()
    anchor = opening
    since: list[Row] = []
    for row in rows:
        since.append(row)
        if row.balance is None:
            continue
        if anchor is not None:
            moved = [signed for r in since if not r.trouble and (signed := r.signed) is not None]
            unknown = [r for r in since if r.trouble or r.signed is None]
            left = row.balance - anchor - sum(moved, Decimal(0))
            if not unknown and left == 0:
                walk.agreeing += 1
            elif not unknown and len(since) == 1 and left == -2 * moved[0]:
                walk.opposed.append(row)
            elif len(unknown) == 1 and _moved_by(unknown[0], abs(left)):
                walk.agreeing += 1
                walk.settled.append((unknown[0], IN if left > 0 else OUT))
        anchor, since = row.balance, []
    return walk


def _moved_by(row: Row, amount: Decimal) -> bool:
    return row.amount is not None and not row.trouble and row.amount.amount == amount


# --- The result ------------------------------------------------------------------------------


def _transaction(
    row: Row, calendar: Calendar, is_card: bool, account_ref: str
) -> ParsedTransaction:
    """The row as the API takes it. Raises with a sentence when any part of it is not certain."""
    if row.trouble:
        raise ValueError(row.trouble)
    if row.amount is None:
        raise ValueError("a date and no amount that can be read; left out")
    days = [calendar.read(when) for when in row.dates]
    if any(day is None for day in days):
        raise ValueError("a date that is not on the calendar; left out")
    signed = row.signed
    if signed is None:
        raise ValueError(
            f"{row.amount.amount:,.2f} with nothing to say whether it is money in or money out; "
            "left out"
        )
    description = row.description
    if not description:
        raise ValueError(f"{row.amount.amount:,.2f} with no description; left out")

    # A thing is bought and then posted, whichever of the two columns the bank prints first.
    dated: list[date] = sorted(day for day in days if day)
    direction = row.direction or OUT  # a zero that nothing decided moves nothing either way
    paid = refunded = False
    if is_card and direction == IN:
        paid = bool(_PAYS_THE_CARD.search(description)) and not _UNDOES.search(description)
        refunded = not paid
    return ParsedTransaction(
        transaction_date=dated[0],
        posted_date=dated[1] if len(dated) > 1 else None,
        description=description,
        merchant=normalize_description(description),
        amount=row.amount.amount,
        direction=direction,
        dedupe_key=dedupe_key(account_ref, dated[0], signed, description),
        is_probable_transfer=paid,
        is_probable_refund=refunded,
        source_type=row.section.title[:_SOURCE_TYPE_LENGTH] if row.section else None,
    )


def _without_repeated_checks(
    kept: list[tuple[Row, ParsedTransaction]], warnings: list[str]
) -> list[tuple[Row, ParsedTransaction]]:
    """Drop a check from the list of checks when the activity already has it by number."""
    listed = [t for row, t in kept if row.check is None]
    repeated = {
        id(row)
        for row, check in kept
        if row.check
        and any(
            t.amount == check.amount and re.search(rf"\b0*{int(row.check)}\b", t.description)
            for t in listed
        )
    }
    if repeated:
        warnings.append(
            f"{len(repeated)} {'check is' if len(repeated) == 1 else 'checks are'} on this "
            "statement twice, in the activity and in a list of checks. Each was counted once."
        )
    return [(row, t) for row, t in kept if id(row) not in repeated]


def _signed_balances(figures: list[Figure], is_card: bool) -> list[Decimal]:
    """The different balances stated, in the order the statement gives them."""
    return list(dict.fromkeys(_signed(figure, owed=is_card) for figure in figures))


def _reconcile(
    kept: list[tuple[Row, ParsedTransaction]],
    calendar: Calendar,
    openings: list[Decimal],
    closings: list[Decimal],
    is_card: bool,
    warnings: list[str],
) -> tuple[StatementSummary, str]:
    """The checkpoint, and the sentence saying whether the rows prove it."""
    transactions = [t for _, t in kept]
    signed = [t.amount if t.direction == IN else -t.amount for t in transactions]
    total = sum(signed, Decimal(0))
    period = calendar.period
    start = period.start if period else None
    end = period.end if period else None

    proved = next(((a, b) for a in openings for b in closings if a + total == b), None)
    if proved is None and len(openings) > 1 and len(closings) > 1:
        raise PdfParseError(
            "This PDF states several opening and closing balances, and its rows fit no pair of "
            "them. It may cover more than one account, so nothing was imported."
        )
    opening, closing = proved or (
        openings[0] if openings else None,
        closings[-1] if closings else None,
    )

    running = [
        (t.transaction_date, row.balance, moved)
        for (row, t), moved in zip(kept, signed, strict=True)
    ]
    chained = False
    if opening is None or closing is None:
        before = len(warnings)
        last, first = _checkpoint_balances(running, warnings)
        known = sum(balance is not None for _, balance, _ in running)
        chained = known > 1 and len(warnings) == before
        opening = first if opening is None else opening
        closing = last if closing is None else closing

    def said(balance: Decimal) -> str:
        figure = f"${abs(balance):,.2f}"
        if is_card and balance:
            return figure + (" owed" if balance < 0 else " in credit")
        return ("-" if balance < 0 else "") + figure

    rows = f"{len(transactions)} row{'' if len(transactions) == 1 else 's'}"
    if opening is None or closing is None:
        missing = " or ".join(
            name for name, value in (("opening", opening), ("closing", closing)) if value is None
        )
        verdict = (
            f"Not checked: no {missing} balance was found in this PDF, so nothing proves that "
            "every row was read. Compare the rows with the statement."
        )
    elif opening + total == closing and (proved or chained):
        verdict = (
            f"Checked: {said(opening)} at the start plus {rows} comes to {said(closing)} at the "
            "end, so every row was read."
        )
    elif opening + total == closing:
        verdict = (
            f"Not checked: this PDF does not state both balances, so nothing proves that every one "
            f"of its rows was read. {rows} found; compare them with the statement."
        )
    else:
        off = abs(closing - opening - total)
        verdict = (
            f"Does not add up, off by ${off:,.2f}: {said(opening)} at the start plus {rows} comes "
            f"to {said(opening + total)}, and the statement ends at {said(closing)}. A row may be "
            "missing or read the wrong way."
        )

    effective = [t.posted_date or t.transaction_date for t in transactions]
    return (
        StatementSummary(
            period_start=start or min(effective),
            period_end=end or max(effective),
            opening_balance=opening,
            closing_balance=closing,
        ),
        verdict,
    )
