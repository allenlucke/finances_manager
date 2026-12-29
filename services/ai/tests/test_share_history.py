"""A share-level history somebody put together from a provider's statements.

Every file here is made up: ordinary fund tickers, invented plan codes, round figures.
"""

from datetime import date
from decimal import Decimal

import pytest

from finances_ai.ingest import parse_csv

ONE_ORDER = "Date,Type,Pay Date,Source,Fund,Ticker,Shares,Price,Amount\n"
OTHER_ORDER = "Date,Type,Pay Date,Fund,Ticker,Shares,Price,Amount,Source\n"


def D(value: str) -> Decimal:
    return Decimal(value)


def moves(result):
    return [
        (m.trade_date.day, m.kind, m.symbol, m.quantity, m.cash, m.stated_value, m.flow)
        for m in result.movements
    ]


def test_both_column_orders_read_as_the_same_file():
    one = parse_csv(
        ONE_ORDER + "2025-06-03,Contribution,2025-05-30,Employer,Total Market ETF,VTI,1.500,"
        "200.00,300.00\n"
    )
    other = parse_csv(
        OTHER_ORDER + "2025-06-03,Contribution,2025-05-30,Total Market ETF,VTI,1.500,200.00,"
        "300.00,Employer\n"
    )

    assert one == other
    assert one.source_format == "share_history"
    assert one.warnings == []
    move = one.movements[0]
    assert (move.trade_date, move.pay_date) == (date(2025, 6, 3), date(2025, 5, 30))
    assert (move.symbol, move.security_name) == ("VTI", "Total Market ETF")
    # Straight into the fund: no cash was ever in the account.
    assert (move.kind, move.quantity, move.cash) == ("in_kind", D("1.500"), D("0"))
    assert (move.stated_value, move.price, move.flow) == (D("300.00"), D("200.00"), "put_in")
    assert move.description == "Contribution (Employer) VTI"
    # The file names no account, so nothing pretends it does.
    assert move.account_key is None and move.account_mask is None
    assert one.covers.first_day == one.covers.last_day == date(2025, 6, 3)
    assert not one.covers.stated


def test_only_the_five_columns_are_needed_and_other_files_are_left_alone():
    bare = parse_csv("Amount,Price,Shares,Fund,Date\n$10.00,5.00,2,PLAN FUND ONE,06/03/2025\n")
    assert moves(bare) == [(3, "in_kind", None, D("2"), D("0"), D("10.00"), "put_in")]
    assert bare.movements[0].security_name == "PLAN FUND ONE"
    # With no type, the row's signs are all there is, and the file says it went by them.
    assert bare.warnings[0].startswith("1 row of a type this reader does not know, '(blank)'")

    assert parse_csv("Date,Description,Amount\n06/03/2025,LUNCH,-9\n").source_format == "generic"


def test_a_dividend_is_cash_in_and_its_reinvestment_a_purchase_with_it():
    result = parse_csv(
        ONE_ORDER + "2025-06-10,Dividend Payment,,,Total Market ETF,VTI,,,4.00\n"
        "2025-06-10,Dividend Reinvestment,,,Total Market ETF,VTI,0.020,200.00,4.00\n"
    )

    assert moves(result) == [
        (10, "cash", None, D("0"), D("4.00"), None, "income"),
        (10, "trade", "VTI", D("0.020"), D("-4.00"), None, None),
    ]
    assert result.warnings == []
    assert [(t.direction, t.amount, t.is_probable_transfer) for t in result.transactions] == [
        ("credit", D("4.00"), False),
        ("debit", D("4.00"), True),
    ]


@pytest.mark.parametrize("amount", ["4.00", "-4.00"])
def test_a_reinvestment_takes_cash_out_however_its_amount_is_signed(amount):
    result = parse_csv(
        ONE_ORDER + "2025-06-10,Dividend Payment,,,Total Market ETF,VTI,-,-,4.00\n"
        f"2025-06-10,Dividend Reinvestment,,,Total Market ETF,VTI,0.020,200.00,{amount}\n"
    )
    assert sum(m.cash for m in result.movements) == 0


def test_reinvestments_with_no_payment_anywhere_are_shares_that_came_in():
    result = parse_csv(
        ONE_ORDER + "2025-06-10,Dividend Reinvestment,,,Total Market ETF,VTI,0.020,200.00,4.00\n"
    )
    assert moves(result) == [(10, "in_kind", "VTI", D("0.020"), D("0"), D("4.00"), "income")]


def test_the_shares_a_dividend_was_paid_on_are_not_added():
    result = parse_csv(
        ONE_ORDER + "2025-06-10,Dividend Payment,,,Total Market ETF,VTI,10.000,0.40,4.00\n"
        "2025-06-10,Dividend Reinvestment,,,Total Market ETF,VTI,0.020,200.00,4.00\n"
    )
    assert [m.quantity for m in result.movements] == [D("0"), D("0.020")]
    assert [m.cash for m in result.movements] == [D("4.00"), D("-4.00")]
    assert result.movements[0].price is None
    assert result.warnings == [
        "1 row lists shares beside a dividend paid in cash. Those are the shares it was paid on, "
        "so they were not added."
    ]


@pytest.mark.parametrize("sale", ["Sale", "Fee Sale", "Advisory Fee"])
@pytest.mark.parametrize(("shares", "fee"), [("-0.010", "-2.00"), ("0.010", "2.00")])
def test_a_fee_and_the_sale_that_paid_it_come_to_nothing(sale, shares, fee):
    result = parse_csv(
        ONE_ORDER + f"2025-06-12,{sale},,,Total Market ETF,VTI,{shares},200.00,2.00\n"
        f"2025-06-13,Advisory Fee,,,,,,,{fee}\n"
    )
    assert moves(result) == [
        (12, "trade", "VTI", D("-0.010"), D("2.00"), None, None),
        (13, "cash", None, D("0"), D("-2.00"), None, "fee"),
    ]


def test_a_fee_with_shares_and_no_row_of_its_own_took_the_shares():
    row = "2025-06-12,Advisory Fee,,,Total Market ETF,VTI,-0.010,200.00,-2.00\n"
    result = parse_csv(ONE_ORDER + row)
    assert moves(result) == [(12, "in_kind", "VTI", D("-0.010"), D("0"), D("2.00"), "fee")]
    assert result.transactions[0].direction == "debit"

    # One in another month has nothing to do with it.
    result = parse_csv(ONE_ORDER + row + "2025-09-12,Advisory Fee,,,,,,,-2.00\n")
    assert result.movements[0].kind == "in_kind"


def test_money_put_in_and_taken_out_with_and_without_shares():
    result = parse_csv(
        ONE_ORDER + "2025-06-02,Rollover Contribution,,,,,,,100.00\n"
        "2025-06-03,Purchase,,,Plan Fund,PLAN01,10.000,10.00,100.00\n"
        "2025-06-04,Withdrawal,,,Plan Fund,PLAN01,-1.000,10.00,-10.00\n"
        "2025-06-05,Fee refund,,,,,,,1.00\n"
    )
    assert moves(result) == [
        (2, "cash", None, D("0"), D("100.00"), None, "put_in"),
        (3, "trade", "PLAN01", D("10.000"), D("-100.00"), None, None),
        (4, "in_kind", "PLAN01", D("-1.000"), D("0"), D("10.00"), "put_in"),
        (5, "cash", None, D("0"), D("1.00"), None, "fee"),
    ]
    signed = [t.amount if t.direction == "credit" else -t.amount for t in result.transactions]
    assert signed == [D("100.00"), D("-100.00"), D("-10.00"), D("1.00")]


def test_a_money_market_share_is_a_dollar():
    result = parse_csv(
        ONE_ORDER + "2025-06-03,Contribution,,,Money Market,ZZZXX,25.000,1.00,25.00\n"
    )
    assert moves(result) == [(3, "cash", None, D("0"), D("25.000"), None, "put_in")]


def test_what_cannot_be_read_is_said_with_its_line_and_kept_as_a_hole():
    result = parse_csv(
        ONE_ORDER + "2025-06-03,Contribution,,,Plan Fund,PLAN01,10.000,10.00,100.00\n"
        "2025-06-04,Contribution,,,Plan Fund,PLAN01,ten,10.00,100.00\n"
        '2025-06-05,Contribution,,,Plan Fund,PLAN01,10.000,10.00,"84,31"\n'
        "2025-06-06,Contribution,,,Plan Fund,PLAN01,10.000,99.00,100.00\n"
        "someday,Contribution,,,Plan Fund,PLAN01,10.000,10.00,100.00\n"
        "2025-06-09,Contribution,,,Plan Fund,PLAN01,,10.00,100.00\n"
        "2025-06-10,Contribution,,,,,1.000,10.00,10.00\n"
        "2025-06-11,Contribution,,,Plan Fund,PLAN01,,,\n"
        "Put together from the statements\n"
    )

    assert result.warnings == [
        "line 6: 'someday' cannot be read as a date. Dates here are year-month-day, "
        "like 2026-03-25. This row was left out.",
        "line 3: not kept: the shares 'ten' cannot be read as a number",
        "line 4: not kept: the amount '84,31' cannot be read as a number",
        "line 5: not kept: 10 at 99.00 does not come to 100.00",
        "line 7: not kept: it should move shares and has no share count",
        "line 8: not kept: it moves shares and names no fund",
        "line 9: left out, because it moves no shares and no money",
    ]
    assert [m.trade_date.day for m in result.movements if not m.readable] == [4, 5, 6, 9, 10]
    assert all(m.quantity == m.cash == 0 for m in result.movements if not m.readable)
    assert len(result.transactions) == 1


def test_a_type_nobody_knows_goes_by_its_signs_and_says_so():
    result = parse_csv(
        ONE_ORDER + "2025-06-03,Glide path,,,Plan Fund,PLAN01,-1.000,10.00,10.00\n"
        "2025-06-03,Glide path,,,Plan Fund Two,PLAN02,2.000,5.00,-10.00\n"
    )
    assert [(m.kind, m.cash) for m in result.movements] == [
        ("trade", D("10.00")),
        ("trade", D("-10.00")),
    ]
    assert result.warnings == [
        "2 rows of a type this reader does not know, 'Glide path', went by their signs: shares "
        "and money moving opposite ways are a trade, and the rest is money put in or taken out."
    ]


def test_an_account_named_above_the_table_is_told_by_its_last_four():
    above = "Account Number : 000112345678\n"
    row = "2025-06-03,Contribution,,,Plan Fund,PLAN01,1.000,10.00,10.00\n"
    assert parse_csv(above + ONE_ORDER + row).account_mask == "5678"
    assert parse_csv(ONE_ORDER + row).account_mask is None


def test_shares_rounded_to_zero_are_left_out_and_said_once():
    result = parse_csv(
        ONE_ORDER + "2025-06-03,Contribution,,,Plan Fund,PLAN01,10.000,10.00,100.00\n"
        "2025-06-10,Dividend Reinvestment,,,Plan Fund Two,PLAN02,0,72.40,0.02\n"
        # Half a thousandth of a share at 72.40 is 0.0362, so up to 0.04.
        "2025-06-11,Rebalance,,,Plan Fund Two,PLAN02,-0,72.40,-0.04\n"
        # Less than a cent at this price, and a cent is still let pass.
        "2025-06-11,Rebalance,,,Plan Fund,PLAN01,0.000,10.00,0.01\n"
    )

    assert result.warnings == [
        "3 rows moved less than a thousandth of a share each, which the file shows as 0: $0.07 in "
        "all. They are left out."
    ]
    assert moves(result) == [(3, "in_kind", "PLAN01", D("10.000"), D("0"), D("100.00"), "put_in")]
    assert len(result.transactions) == 1
    # As an earlier import kept them, so that it can be found and dropped.
    assert [
        (m.trade_date.day, m.description, m.symbol, m.security_name, m.quantity, m.cash, m.readable)
        for m in result.rounded_to_zero
    ] == [
        (10, "Dividend Reinvestment PLAN02", "PLAN02", "Plan Fund Two", D("0"), D("0"), False),
        (11, "Rebalance PLAN02", "PLAN02", "Plan Fund Two", D("0"), D("0"), False),
        (11, "Rebalance PLAN01", "PLAN01", "Plan Fund", D("0"), D("0"), False),
    ]
    assert result.covers.last_day == date(2025, 6, 11)


def test_one_row_rounded_to_zero_is_said_as_one():
    result = parse_csv(ONE_ORDER + "2025-06-10,Purchase,,,Plan Fund,PLAN01,0,10.00,0.01\n")
    assert result.warnings == [
        "1 row moved less than a thousandth of a share, which the file shows as 0: $0.01. "
        "It is left out."
    ]


@pytest.mark.parametrize(
    "figures",
    [
        ",72.40,0.02",  # no count at all
        "-,72.40,0.02",
        "0,72.40,0.05",  # a cent more than rounding can hide
        "0,72.40,25.00",
        "0,,0.02",  # no price to hold it against
        "0,0.00,0.02",
        "0,72.40,",
    ],
)
def test_no_share_count_that_rounding_does_not_explain_is_still_a_hole(figures):
    result = parse_csv(ONE_ORDER + f"2025-06-10,Rebalance,,,Plan Fund Two,PLAN02,{figures}\n")
    assert result.warnings == ["line 2: not kept: it should move shares and has no share count"]
    assert [m.readable for m in result.movements] == [False]
    assert result.rounded_to_zero == []


@pytest.mark.parametrize(
    ("other", "left_out"), [("1.000", True), ("1.00", True), ("1.00000", False)]
)
def test_a_file_that_shows_more_decimals_hides_less(other, left_out):
    result = parse_csv(
        ONE_ORDER + f"2025-06-03,Contribution,,,Plan Fund,PLAN01,{other},10.00,10.00\n"
        "2025-06-10,Rebalance,,,Plan Fund Two,PLAN02,0,72.40,0.04\n"
    )
    assert bool(result.rounded_to_zero) is left_out
    assert all(m.readable for m in result.movements) is left_out


@pytest.mark.parametrize(("finer_on", "left_out"), [("2026-01-05", True), ("2025-07-01", False)])
def test_a_row_is_held_to_the_decimals_of_rows_near_it(finer_on, left_out):
    # Several statements in one file: three decimals one year and six the next.
    result = parse_csv(
        ONE_ORDER + "2025-06-03,Contribution,,,Plan Fund,PLAN01,1.000,10.00,10.00\n"
        "2025-06-10,Rebalance,,,Plan Fund Two,PLAN02,0,72.40,0.04\n"
        f"{finer_on},Contribution,,,Plan Fund,PLAN01,1.000000,10.00,10.00\n"
    )
    assert bool(result.rounded_to_zero) is left_out


def test_a_fee_in_shares_too_few_to_show_is_not_a_fee_paid_in_cash():
    # Three funds each gave up shares for one fee. One gave up too few to show. Were that row taken
    # as a fee paid in cash, the other two would be read as sales that paid for it, and $7.00 of cash
    # would be left in the account that the plan in fact took.
    result = parse_csv(
        ONE_ORDER + "2025-06-03,Contribution,,,Plan Fund,PLAN01,10.000,10.00,100.00\n"
        "2025-06-27,Advisory Fee,,,Plan Fund,PLAN01,-0.400,10.00,-4.00\n"
        "2025-06-27,Advisory Fee,,,Plan Fund Two,PLAN02,-0.150,20.00,-3.00\n"
        "2025-06-27,Advisory Fee,,,Plan Fund Three,PLAN03,-0,50.00,-0.02\n"
    )
    fees = [m for m in result.movements if m.flow == "fee"]
    assert [(m.kind, m.symbol, m.quantity, m.cash, m.stated_value) for m in fees] == [
        ("in_kind", "PLAN01", D("-0.400"), D("0"), D("4.00")),
        ("in_kind", "PLAN02", D("-0.150"), D("0"), D("3.00")),
    ]
    assert sum(m.cash for m in result.movements) == 0
    assert [m.description for m in result.rounded_to_zero] == ["Advisory Fee PLAN03"]
    assert result.warnings == [
        "1 row moved less than a thousandth of a share, which the file shows as 0: $0.02. "
        "It is left out."
    ]


def test_a_dividend_or_a_fee_of_a_cent_is_still_cash():
    result = parse_csv(
        ONE_ORDER + "2025-06-10,Dividend Payment,,,Plan Fund,PLAN01,,,0.01\n"
        "2025-06-10,Dividend Payment,,,Plan Fund,PLAN01,0,10.00,0.01\n"
        "2025-06-12,Advisory Fee,,,,,,,-0.01\n"
    )
    assert [m.cash for m in result.movements] == [D("0.01"), D("0.01"), D("-0.01")]
    assert result.warnings == [] and result.rounded_to_zero == []
