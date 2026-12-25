"""PDF statements, from PDFs these tests write themselves (see pdf_maker). Every name is made up.

Each statement's figures were added up by hand first; the reader is held to that sum.
"""

from __future__ import annotations

import io
from datetime import date
from decimal import Decimal

import pytest
from fastapi.testclient import TestClient
from pypdf import PdfReader, PdfWriter

from finances_ai.app import app
from finances_ai.ingest import PdfParseError, parse_pdf
from finances_ai.ingest.pdf_text import MAX_BYTES, MAX_PAGES
from pdf_maker import Page, make_pdf

HEADINGS = ((40, "Date"), (90, "Description"), (-400, "Withdrawals"), (-480, "Deposits"), (-560, "Balance"))
AMOUNTS = ((40, "Date"), (90, "Description"), (-560, "Amount"))


def top(period="December 12, 2026 through January 11, 2027", opening="$1,000.00", closing="$2,296.19"):
    page = Page().line((40, "First Sample Bank")).line((40, "Statement period"), (300, period)).down()
    if opening:
        page.line((40, "Beginning balance"), (-560, opening))
    if closing:
        page.line((40, "Ending balance"), (-560, closing))
    return page.down()


def rows_on(page, *rows):
    for row in rows:
        page.line(*row)
    return page


def checking():
    """1,000.00 - 84.31 + 1,500.00 - 119.50 = 2,296.19, over New Year."""
    return rows_on(
        top().line(*HEADINGS),
        ((40, "12/14"), (90, "MAPLE STREET GROCERY"), (-400, "84.31"), (-560, "915.69")),
        ((90, "CARD 0001 SPRINGFIELD"),),
        ((40, "12/31"), (90, "EXAMPLE CO PAYROLL"), (-480, "1,500.00"), (-560, "2,415.69")),
        ((40, "01/03"), (90, "TOWN WATER"), (-400, "119.50"), (-560, "2,296.19")),
    )


def read(*pages):
    return parse_pdf(make_pdf(list(pages)), account_ref="7")


def signed(result):
    return [
        t.amount if t.direction == "credit" else -t.amount for t in result.transactions
    ]


def money(*figures):
    return [Decimal(figure) for figure in figures]


class TestChecking:
    def test_columns_decide_direction_and_the_period_decides_the_year(self):
        result = read(checking())

        assert result.source_format == "pdf"
        assert signed(result) == money("-84.31", "1500.00", "-119.50")
        assert [t.transaction_date for t in result.transactions] == [
            date(2026, 12, 14),
            date(2026, 12, 31),
            date(2027, 1, 3),
        ]
        assert result.statement.period_start == date(2026, 12, 12)
        assert result.statement.period_end == date(2027, 1, 11)
        assert result.statement.opening_balance == Decimal("1000.00")
        assert result.statement.closing_balance == Decimal("2296.19")
        assert result.warnings == [
            "Checked: $1,000.00 at the start plus 3 rows comes to $2,296.19 at the end, "
            "so every row was read."
        ]

    def test_a_description_over_two_lines_is_one_description(self):
        first = read(checking()).transactions[0]
        assert first.description == "MAPLE STREET GROCERY CARD 0001 SPRINGFIELD"

    def test_an_amount_on_the_second_line_belongs_to_the_row(self):
        page = rows_on(
            top(closing="$915.69").line(*HEADINGS),
            ((40, "12/14"), (90, "POINT OF SALE PURCHASE")),
            ((90, "MAPLE STREET GROCERY"), (-400, "84.31"), (-560, "915.69")),
        )
        result = read(page)
        assert signed(result) == money("-84.31")
        assert result.transactions[0].description == "POINT OF SALE PURCHASE MAPLE STREET GROCERY"
        assert result.warnings[0].startswith("Checked")

    def test_a_figure_in_the_description_stays_there(self):
        page = rows_on(
            top(closing="$986.90").line(*HEADINGS),
            ((40, "12/14"), (90, "CAFE 12.00 EUR AT 1.0916"), (-400, "13.10"), (-560, "986.90")),
        )
        result = read(page)
        assert signed(result) == money("-13.10")
        assert result.transactions[0].description == "CAFE 12.00 EUR AT 1.0916"

    def test_a_description_that_touches_the_amount(self):
        page = rows_on(
            top(closing="$915.69").line(*HEADINGS),
            ((40, "12/14"), (150, "MAPLE STREET GROCERY AND HARDWARE CO"), (-370, "84.31"), (-560, "915.69")),
        )
        result = read(page)
        assert signed(result) == money("-84.31")
        assert result.transactions[0].description == "MAPLE STREET GROCERY AND HARDWARE CO"

    def test_the_running_balance_outranks_a_figure_out_of_its_column(self):
        page = rows_on(
            top(closing="$925.69").line(*HEADINGS),
            ((40, "12/14"), (90, "SHOP"), (-400, "84.31"), (-560, "915.69")),
            ((40, "12/15"), (90, "REFUND"), (-400, "20.00"), (-560, "935.69")),
            ((40, "12/16"), (90, "SHOP"), (-400, "10.00"), (-560, "925.69")),
        )
        result = read(page)
        assert signed(result) == money("-84.31", "20.00", "-10.00")
        assert result.warnings[0].startswith("Checked")
        assert "The balance was believed" in result.warnings[1]

    def test_headings_repeated_on_every_page_are_not_rows_or_descriptions(self):
        def furniture(page, number):
            page.y = 700
            page.line((40, "First Sample Bank, 1 Example Way")).line((40, f"Page {number} of 2"))
            return page

        first = rows_on(
            top(closing="$900.00").line(*HEADINGS),
            ((40, "12/14"), (90, "SHOP ONE"), (-400, "40.00"), (-560, "960.00")),
        )
        first.line((90, "(continued on next page)"))
        second = Page().line((40, "First Sample Bank")).line((40, "Account activity (continued)"))
        second.line(*HEADINGS)
        rows_on(
            second,
            # Longer words move every column on this page, so its own headings must be the ones used.
            ((40, "12/15"), (90, "SHOP TWO WITH A MUCH LONGER NAME THAN THAT"), (-400, "60.00"), (-560, "900.00")),
        )
        result = read(furniture(first, 1), furniture(second, 2))

        assert signed(result) == money("-40.00", "-60.00")
        assert result.transactions[0].description == "SHOP ONE"
        assert len(result.warnings) == 1
        assert result.warnings[0].startswith("Checked")

    def test_a_page_without_headings_is_settled_by_the_running_balance(self):
        second = rows_on(
            Page(),
            ((40, "01/03"), (90, "TOWN WATER"), (-400, "119.50"), (-560, "2,176.69")),
            ((40, "01/04"), (90, "REFUND FROM TOWN"), (-480, "19.50"), (-560, "2,196.19")),
            ((40, "01/05"), (90, "TOWN GAS"), (-400, "100.00"), (-560, "2,096.19")),
        )
        first = checking()
        first.texts = [t for t in first.texts if t[3] != "$2,296.19"]
        first.y = 90
        first.at(500, "$2,096.19")
        result = read(first, second)
        assert signed(result)[3:] == money("-119.50", "19.50", "-100.00")
        assert result.warnings[0].startswith("Checked")

    def test_a_minus_in_a_single_column_makes_the_rest_money_in(self):
        page = rows_on(
            top(closing="$1,415.69").line(*AMOUNTS),
            ((40, "12/14"), (90, "SHOP"), (-560, "-84.31")),
            ((40, "12/15"), (90, "PAYROLL"), (-560, "500.00")),
        )
        assert signed(read(page)) == money("-84.31", "500.00")

    @pytest.mark.parametrize("printed", ["84.31-", "(84.31)", "84.31 DR", "-$84.31", "$84.31-"])
    def test_every_way_a_bank_marks_money_out(self, printed):
        page = rows_on(
            top(closing="$915.69").line(*AMOUNTS),
            ((40, "12/14"), (90, "SHOP"), (-560, printed)),
        )
        result = read(page)
        assert signed(result) == money("-84.31")
        assert result.transactions[0].description == "SHOP"

    def test_sections_decide_when_one_column_holds_everything(self):
        page = top(closing="$1,355.69").line((40, "Deposits and additions")).line(*AMOUNTS)
        page.line((40, "12/15"), (90, "PAYROLL"), (-560, "500.00"))
        page.line((40, "Total deposits and additions"), (-560, "$500.00")).down()
        page.line((40, "ATM & debit card withdrawals")).line(*AMOUNTS)
        page.line((40, "12/14"), (90, "SHOP"), (-560, "84.31")).down()
        page.line((40, "Checks paid"))
        page.line((40, "1201"), (90, "12/18"), (-200, "40.00"), (300, "1202 *"), (350, "12/19"), (-460, "20.00"))
        page.down().line((40, "Daily ending balance"))
        page.line((40, "12/14"), (-200, "915.69"), (300, "12/15"), (-460, "1,415.69"))
        page.line((40, "12/19"), (-200, "1,355.69"))
        result = read(page)

        assert signed(result) == money("500.00", "-84.31", "-40.00", "-20.00")
        assert [t.description for t in result.transactions][2:] == ["Check 1201", "Check 1202"]
        assert result.transactions[1].source_type == "ATM & debit card withdrawals"
        assert len(result.warnings) == 1 and result.warnings[0].startswith("Checked")

    def test_a_check_in_the_activity_and_in_the_list_is_counted_once(self):
        page = rows_on(
            top(closing="$960.00").line(*HEADINGS),
            ((40, "12/18"), (90, "CHECK 1201"), (-400, "40.00"), (-560, "960.00")),
        )
        page.down().line((40, "Checks paid")).line((40, "1201"), (90, "12/18"), (-200, "40.00"))
        result = read(page)
        assert signed(result) == money("-40.00")
        assert "twice" in result.warnings[1]

    def test_a_heading_it_does_not_know_ends_the_one_above(self):
        """Rows under it must not be taken for deposits because deposits came before."""
        page = top(closing="$1,415.69").line((40, "Deposits")).line(*AMOUNTS)
        page.line((40, "12/15"), (90, "PAYROLL"), (-560, "500.00")).down()
        page.line((40, "Sent with QuickSample")).line(*AMOUNTS)
        page.line((40, "12/16"), (90, "A NEIGHBOUR"), (-560, "84.31"))
        result = read(page)
        assert signed(result) == money("500.00")
        assert any("nothing to say whether it is money in" in w for w in result.warnings)

    @pytest.mark.parametrize(("total", "count"), [("$500.00", 1), ("$700.00", 0)])
    def test_a_heading_with_its_total_counts_only_when_the_rows_come_to_it(self, total, count):
        """Otherwise it is the last line of a summary, and would name every row below a deposit."""
        page = top(closing="$1,500.00").line((40, "Deposits"), (-560, total)).line(*AMOUNTS)
        page.line((40, "12/15"), (90, "PAYROLL"), (-560, "500.00"))
        if count:
            assert signed(read(page)) == money("500.00")
        else:
            with pytest.raises(PdfParseError, match="No row"):
                read(page)

    def test_a_dated_balance_is_a_balance(self):
        page = Page().line((40, "Statement period 03/01/2026 - 03/31/2026")).down().line(*HEADINGS)
        rows_on(
            page,
            ((40, "03/01"), (90, "Beginning balance"), (-560, "100.00")),
            ((40, "03/02"), (90, "NEW BALANCE STORE 12"), (-400, "60.00"), (-560, "40.00")),
            ((40, "03/31"), (90, "Ending balance"), (-560, "40.00")),
        )
        result = read(page)
        assert [t.description for t in result.transactions] == ["NEW BALANCE STORE 12"]
        assert result.warnings[0].startswith("Checked: $100.00")


class TestCard:
    def page(self, closing="$159.31"):
        """Owed 500.00, paid 500.00, bought 84.31 + 95.00, returned 20.00: 159.31 owed."""
        page = Page().line((40, "First Sample Card")).line((40, "Opening/Closing Date"), (300, "12/12/26 - 01/11/27"))
        page.line((40, "Previous Balance"), (-300, "$500.00")).line((40, "New Balance"), (-300, closing))
        page.line((40, "Minimum Payment Due"), (-300, "$25.00")).line((40, "Payment Due Date"), (-300, "02/05/27"))
        page.line((40, "Credit Limit"), (-300, "$5,000.00")).down()
        page.line((40, "PAYMENTS AND OTHER CREDITS"))
        page.line((40, "12/20"), (90, "PAYMENT THANK YOU"), (-560, "-500.00"))
        page.line((40, "12/22"), (90, "MAPLE STREET BOOKS"), (-560, "-20.00")).down()
        page.line((40, "PURCHASES"))
        page.line((40, "12/10"), (90, "12/13"), (140, "MAPLE STREET GROCERY"), (-560, "84.31"))
        page.line((40, "01/02"), (90, "01/03"), (140, "TOWN HARDWARE"), (-560, "95.00")).down()
        page.line((40, "2027 Totals Year-to-Date")).line((40, "Total fees charged in 2027"), (-560, "$0.00"))
        return page

    def test_a_payment_reduces_what_is_owed(self):
        result = read(self.page())

        assert signed(result) == money("500.00", "20.00", "-84.31", "-95.00")
        assert result.statement.opening_balance == Decimal("-500.00")
        assert result.statement.closing_balance == Decimal("-159.31")
        assert result.warnings[0] == (
            "Checked: $500.00 owed at the start plus 4 rows comes to $159.31 owed at the end, "
            "so every row was read."
        )
        assert result.warnings[1].startswith("Read as a card statement")

    def test_a_payment_is_a_transfer_and_a_return_is_a_refund(self):
        paid, returned, bought, _ = read(self.page()).transactions
        assert (paid.is_probable_transfer, paid.is_probable_refund) == (True, False)
        assert (returned.is_probable_transfer, returned.is_probable_refund) == (False, True)
        assert (bought.is_probable_transfer, bought.is_probable_refund) == (False, False)

    def test_both_dates_are_kept(self):
        bought = read(self.page()).transactions[2]
        assert (bought.transaction_date, bought.posted_date) == (date(2026, 12, 10), date(2026, 12, 13))
        assert bought.description == "MAPLE STREET GROCERY"

    def test_reference_numbers_and_undated_interest(self):
        page = Page().line((40, "Statement Closing Date 01/11/2027")).line((40, "Previous balance"), (-300, "$100.00"))
        page.line((40, "New balance"), (-300, "$66.31")).line((40, "Minimum payment due"), (-300, "$25.00")).down()
        page.line((40, "Payments"))
        page.line((40, "12/20"), (90, "12/20"), (140, "8812345678901"), (230, "AUTOPAY"), (-560, "$100.00CR"))
        page.line((40, "Purchases"))
        page.line((40, "12/18"), (90, "12/19"), (140, "2412345678901"), (230, "SHOP"), (-560, "$54.31"))
        page.line((40, "Interest charged")).line((40, "Interest charge on purchases"), (-560, "$12.00"))
        result = read(page)
        assert signed(result) == money("100.00", "-54.31")
        assert [t.description for t in result.transactions] == ["AUTOPAY", "SHOP"]
        assert result.warnings[0].startswith("Does not add up, off by $12.00")
        assert "page 1, line 10: an amount with no date beside it, left out." in result.warnings

    def test_a_missing_row_shows_as_the_amount_it_is_off_by(self):
        result = read(self.page(closing="$189.31"))
        assert result.warnings[0].startswith("Does not add up, off by $30.00: ")
        # The statement's own balance is still the balance.
        assert result.statement.closing_balance == Decimal("-189.31")
        assert len(result.transactions) == 4


class TestWhatIsNotGuessed:
    def test_a_direction_nothing_decides_is_a_warning_with_its_place(self):
        page = rows_on(
            top(closing=None).line(*AMOUNTS),
            ((40, "12/14"), (90, "SOMETHING"), (-560, "84.31")),
            ((40, "12/15"), (90, "MARKED"), (-560, "10.00 CR")),
            ((40, "12/16"), (90, "MARKED"), (-560, "10.00 DR")),
        )
        result = read(page)
        assert signed(result) == money("10.00", "-10.00")
        assert result.warnings[0].startswith("Not checked: no closing balance")
        assert result.warnings[1].startswith("page 1, line 5: 84.31 with nothing to say")

    def test_nothing_is_imported_when_no_row_has_a_direction(self):
        page = rows_on(top().line(*AMOUNTS), ((40, "12/14"), (90, "SOMETHING"), (-560, "84.31")))
        with pytest.raises(PdfParseError, match="No row in this PDF could be read, of 1 found"):
            read(page)

    def test_a_dated_row_with_no_readable_amount_is_reported(self):
        page = checking().line((40, "01/04"), (90, "SMUDGED"), (-400, "84,31"))
        result = read(page)
        assert len(result.transactions) == 3
        assert result.warnings[1] == "page 1, line 10: a date and no amount that can be read; left out"

    def test_an_amount_under_a_row_with_no_date_is_reported(self):
        page = checking().line((40, "Fee for paper"), (-400, "5.00"))
        assert "page 1, line 10: an amount with no date beside it, left out." in read(page).warnings

    def test_no_year_anywhere_is_refused(self):
        page = rows_on(Page().line(*HEADINGS), ((40, "12/14"), (90, "SHOP"), (-400, "84.31")))
        with pytest.raises(PdfParseError, match="no year"):
            read(page)

    def test_two_accounts_in_one_file_are_refused(self):
        savings = top(opening="$50.00", closing="$50.02").line(*HEADINGS)
        savings.line((40, "01/11"), (90, "INTEREST PAID"), (-480, "0.02"), (-560, "50.02"))
        with pytest.raises(PdfParseError, match="more than one account"):
            read(checking(), savings)

    def test_day_first_is_settled_by_the_period(self):
        page = top(period="01/03/2026 to 31/03/2026", closing="$915.69").line(*HEADINGS)
        page.line((40, "04/03"), (90, "SHOP"), (-400, "84.31"), (-560, "915.69"))
        result = read(page)
        assert result.transactions[0].transaction_date == date(2026, 3, 4)
        assert len(result.warnings) == 1

    def test_dates_that_read_both_ways_say_so(self):
        page = rows_on(Page().line(*HEADINGS), ((40, "03/04/2026"), (100, "SHOP"), (-400, "84.31"), (-560, "15.69")))
        result = read(page)
        assert result.transactions[0].transaction_date == date(2026, 3, 4)
        assert any("month/day or day/month" in w for w in result.warnings)


class TestRefusals:
    def test_a_picture_of_a_statement(self):
        with pytest.raises(PdfParseError, match="picture of a statement with no text"):
            parse_pdf(make_pdf([Page()], image_on=(0,)))

    def test_one_page_that_is_a_picture_is_named(self):
        result = parse_pdf(make_pdf([checking(), Page()], image_on=(1,)))
        assert "page 2 is a picture with no text in it, so nothing was read." in result.warnings

    def test_a_pdf_that_is_not_a_statement(self):
        letter = Page().line((40, "Dear neighbour,")).line((40, "The picnic is on 06/14/2026 at noon."))
        letter.line((40, "06/14/2026 is also the day of the parade."))
        with pytest.raises(PdfParseError, match="No transactions were found in this PDF"):
            read(letter)

    @staticmethod
    def locked(password):
        writer = PdfWriter(clone_from=PdfReader(io.BytesIO(make_pdf([checking()]))))
        writer.encrypt(password, owner_password="owner", algorithm="RC4-128")
        out = io.BytesIO()
        writer.write(out)
        return out.getvalue()

    def test_a_password(self):
        with pytest.raises(PdfParseError, match="locked with a password"):
            parse_pdf(self.locked("secret"))

    def test_locked_against_editing_only_is_read(self):
        assert len(parse_pdf(self.locked("")).transactions) == 3

    def test_encryption_that_cannot_be_read_here(self):
        encrypt = (
            f"/ID [<{'00' * 16}> <{'00' * 16}>] /Encrypt << /Filter /Standard /V 5 /R 6 /Length 256 "
            f"/O <{'00' * 48}> /U <{'00' * 48}> /OE <{'00' * 32}> /UE <{'00' * 32}> /P -4 "
            f"/Perms <{'00' * 16}> /CF << /StdCF << /CFM /AESV3 /Length 32 /AuthEvent /DocOpen >> >> "
            "/StmF /StdCF /StrF /StdCF >> "
        )
        with pytest.raises(PdfParseError, match="encrypted|locked"):
            parse_pdf(make_pdf([checking()], extra_trailer=encrypt))

    def test_limits(self):
        with pytest.raises(PdfParseError, match="at most 100"):
            parse_pdf(make_pdf([Page()] * (MAX_PAGES + 1)))
        with pytest.raises(PdfParseError, match="larger than 10 MB"):
            parse_pdf(b"%PDF-1.4" + b"0" * MAX_BYTES)

    @pytest.mark.parametrize("content", [b"%PDF-1.4\nnothing else", b"%PDF-"])
    def test_a_damaged_file(self, content):
        with pytest.raises(PdfParseError, match="PDF"):
            parse_pdf(content)


class TestOverHttp:
    client = TestClient(app)

    def post(self, content, name="statement.pdf"):
        return self.client.post(
            "/parse/pdf?account_ref=7", files={"file": (name, content, "application/octet-stream")}
        )

    def test_a_statement(self):
        response = self.post(make_pdf([checking()]), name="no-extension")
        assert response.status_code == 200
        body = response.json()
        assert body["source_format"] == "pdf"
        assert [t["amount"] for t in body["transactions"]] == ["84.31", "1500.00", "119.50"]

    def test_a_refusal_is_a_sentence_short_enough_to_be_shown_whole(self):
        for content in (b"Date,Amount\n", make_pdf([Page()], image_on=(0,)), self_locked()):
            response = self.post(content)
            assert response.status_code == 422
            # AiServiceClient cuts a verdict at 300 characters.
            assert len(response.json()["detail"]) <= 300


def self_locked():
    return TestRefusals.locked("secret")


class TestTheAccountItIsFor:
    """Only the last four ever leave the reader, and only when the page is plain about them."""

    def told(self, *cells, before=()):
        page = Page().line((40, "First Sample Bank"))
        for row in before:
            page.line(*row)
        page.line(*cells)
        page.line((40, "Statement period"), (300, "December 12, 2026 through January 11, 2027"))
        page.line((40, "Beginning balance"), (-560, "$1,000.00"))
        page.line((40, "Ending balance"), (-560, "$915.69")).down().line(*HEADINGS)
        return read(
            rows_on(
                page,
                ((40, "12/14"), (90, "TRANSFER TO ACCT NO 99998888"), (-400, "84.31"), (-560, "915.69")),
                ((90, "ACCOUNT NUMBER 77776666"),),
            )
        )

    @pytest.mark.parametrize(
        "cells",
        [
            ((40, "Account number: 000012341234"),),
            ((40, "Account number"), (300, "000012341234")),
            ((40, "Account Number: XXXX-XXXX-1234"),),
            ((40, "Account # ****1234"),),
            ((40, "Account number ending in 1234"),),
            ((40, "Card number 4000 0000 0000 1234"),),
            ((40, "Checking ending in: 1234"),),
            ((40, "Account number 000012341234"), (300, "Statement date 01/11/2027")),
        ],
    )
    def test_the_ways_a_number_is_printed(self, cells):
        assert self.told(*cells).account_mask == "1234"

    def test_a_heading_with_the_number_under_it(self):
        heading = ((40, "Statement date"), (200, "Account number"), (400, "Page"))
        result = self.told((40, "01/11/2027"), (200, "000012341234"), (400, "1"), before=[heading])
        assert result.account_mask == "1234"

    @pytest.mark.parametrize(
        "cells",
        [
            # No number at all, which must not become a refusal.
            ((40, "Everyday Checking"),),
            # Somebody else's account, in a sentence.
            ((40, "Overdraft protection from savings account ending in 5678"),),
            ((40, "Automatic payment from account number 5678"),),
            # A suffix: nobody can say which four the person knows it by.
            ((40, "Account number 12345678-01"),),
            ((40, "Account number"), (300, "2026 summary")),
        ],
    )
    def test_says_nothing_when_the_page_is_not_plain(self, cells):
        result = self.told(*cells)
        assert result.account_mask is None
        assert len(result.warnings) == 1

    def test_a_phone_number_under_a_heading_is_not_an_account(self):
        result = self.told((40, "800-555-0134"), before=[((40, "Account number"),)])
        assert result.account_mask is None

    def test_two_numbers_are_not_checked_and_it_says_so(self):
        result = self.told(
            (40, "Account number 000012345678"), before=[((40, "Account number 000012341234"),)]
        )
        assert result.account_mask is None
        assert any("More than one account number" in w for w in result.warnings)

    def test_the_whole_number_is_nowhere_in_the_answer(self):
        answer = self.told((40, "Account number: 000012341234")).model_dump_json()
        assert "000012341234" not in answer
        assert '"account_mask":"1234"' in answer
