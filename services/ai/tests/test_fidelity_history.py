"""Fidelity "Accounts History" — a brokerage transaction export.

The single most important property of this file: **it contains no spending**. Every row is cash
moving in or out of the brokerage, or an investment action. Importing it as ordinary expenses would
inflate a budget by the entire amount being invested — in one real month that was over $28,000.

The fixture is synthetic but reproduces the real shape: a BOM, two blank lines above the header,
several accounts in one file, free-text actions, and legal prose after the data.
"""

from datetime import date
from decimal import Decimal
from pathlib import Path

from finances_ai.categorize import categorize
from finances_ai.ingest import parse_csv
from finances_ai.models import TransactionDirection

SAMPLE = Path(__file__).parent / "fidelity_history.csv"


def read_sample() -> bytes:
    return SAMPLE.read_bytes()


def test_finds_the_header_below_the_bom_and_blank_lines():
    result = parse_csv(read_sample(), account_ref="fidelity")

    assert result.source_format == "fidelity_history"
    assert len(result.transactions) == 5
    # The legal prose and the "Date downloaded" line are not rows, and must not become warnings.
    assert result.warnings == []


def test_uses_the_action_column_for_the_description():
    """The Description column reads "No Description" on every cash movement.

    Taking it literally would leave the ledger full of rows saying nothing.
    """
    result = parse_csv(read_sample(), account_ref="fidelity")

    assert all("No Description" not in t.description for t in result.transactions)
    assert any("Electronic Funds Transfer" in t.description for t in result.transactions)


def test_every_row_carries_its_own_account():
    """A brokerage history spans accounts, so the importer cannot be told one up front.

    Guessing files a child's UTMA activity against a joint account.
    """
    result = parse_csv(read_sample(), account_ref="fidelity")

    assert all(t.account_key for t in result.transactions)
    assert len({t.account_key for t in result.transactions}) == 3


def test_never_exposes_the_full_account_number():
    result = parse_csv(read_sample(), account_ref="fidelity")

    for transaction in result.transactions:
        assert len(transaction.account_mask) == 4
        assert "Z11111111" not in (transaction.account_key or "")


def test_identical_activity_in_two_accounts_does_not_collide():
    """Dedupe keys are scoped to the row's own account.

    Two children receiving the same amount on the same day is ordinary, and must not merge into one
    transaction.
    """
    content = SAMPLE.read_text().replace(
        '08/05/2026,Minor Two (Uniform Transfers to Minors),Z33333333,Electronic Funds Transfer Received (Cash),"",No Description,Cash,,"",USD,"",,,"","","",50,""',
        '08/24/2026,Minor Two (Uniform Transfers to Minors),Z33333333,Electronic Funds Transfer Received (Cash),"",No Description,Cash,,"",USD,"",,,"","","",1000,""',
    )
    result = parse_csv(content, account_ref="fidelity")

    keys = [t.dedupe_key for t in result.transactions]
    assert len(keys) == len(set(keys))


def test_signs_follow_the_amount_column():
    result = parse_csv(read_sample(), account_ref="fidelity")

    received = next(t for t in result.transactions if "Transfer Received" in t.description)
    assert received.direction == TransactionDirection.CREDIT
    assert received.amount == Decimal(1000)

    wire_out = next(t for t in result.transactions if "WIRE TRANSFER TO BANK" in t.description)
    assert wire_out.direction == TransactionDirection.DEBIT
    assert wire_out.amount == Decimal(500)


def test_nothing_in_a_brokerage_history_counts_as_spending():
    """The property that matters most, asserted over the whole file.

    Cash in, cash out, buys and exchanges are all movements or investments — none is a purchase of
    goods or services. A single row leaking through as an expense distorts the budget by its full
    value, and brokerage amounts are large.
    """
    result = parse_csv(read_sample(), account_ref="fidelity")
    suggestions = categorize(result.transactions)

    assert all(s.is_transfer for s in suggestions)
    assert all(s.category is None for s in suggestions)


def test_a_purchase_is_recognised_as_an_investment_not_an_expense():
    result = parse_csv(read_sample(), account_ref="fidelity")
    bought = next(t for t in result.transactions if t.description.startswith("YOU BOUGHT"))

    # Buying a fund moves cash into a holding within the same account. Not spending.
    assert bought.is_probable_transfer is True
    assert categorize([bought])[0].is_transfer is True


def test_the_full_account_number_never_rides_along_in_raw():
    """Same assertion the positions parser has had since its first real file.

    The history format maps an "Account Number" column, and `raw` copied every column — so the
    number sat in the payload right beside the mask that was hiding it.
    """
    result = parse_csv(read_sample(), account_ref="multi")

    assert result.transactions, "fixture parsed nothing"
    for t in result.transactions:
        assert t.account_mask and len(t.account_mask) == 4
        joined = t.model_dump_json()
        assert "Z11111111" not in joined
        assert "Z22222222" not in joined


_HEADER = (
    "Run Date,Account,Account Number,Action,Symbol,Description,Quantity,Amount,Settlement Date\n"
)


def test_a_split_and_a_paper_gain_are_not_money():
    """A share split carried $1,154.20 and a 401(k) lists paper gains. Neither moved a cent."""
    result = parse_csv(
        _HEADER
        + "06/10/2024,Brokerage,Z00000001,DISTRIBUTION SOME CORP (SOME) (Cash),SOME,X,9.4,1154.2,\n"
        + "06/10/2024,Brokerage,Z00000001,DISTRIBUTION SOME CORP (SOME) (Cash),SOME,X,0,12.5,\n"
        + "06/11/2024,Plan,00001,Realized Gain/Loss,,FUND,0,44.10,\n",
        account_ref="1",
    )
    # A distribution that moved no shares was paid in cash, and stays.
    assert [str(t.amount) for t in result.transactions] == ["12.5"]
    assert any(w.startswith("2 rows left out") for w in result.warnings)


def test_a_dividend_is_income_whatever_the_company_is_doing():
    row = parse_csv(
        _HEADER
        + "09/10/2024,Brokerage,Z00000001,"
        + "DIVIDEND RECEIVED SOME CORP COM EXCHANGED FOR C... (Cash),,X,0,5.7,\n",
        account_ref="1",
    ).transactions[0]
    assert row.is_probable_transfer is False
    assert row.direction.value == "credit"


_FULL = (
    "Run Date,Account,Account Number,Action,Symbol,Description,Price,Quantity,"
    "Commission,Fees,Accrued Interest,Amount,Settlement Date\n"
)


def moves(*rows: str):
    """(kind, symbol, shares, cash, readable) for each row, on one made-up account."""
    lines = "".join(f"06/10/2026,Brokerage,Z00000001,{row},\n" for row in rows)
    result = parse_csv(_FULL + lines, account_ref="1")
    kept = [(m.kind, m.symbol, m.quantity, m.cash, m.readable) for m in result.movements]
    return kept, result


def test_a_trade_moves_shares_one_way_and_cash_the_other():
    kept, result = moves(
        "YOU BOUGHT MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,12.50,10,,,,-125",
        "YOU SOLD MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,20,-4,,0.02,,79.98",
        "REINVESTMENT MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,12.50,0.4,,,,-5",
        "DIVIDEND RECEIVED MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,,,,,,5",
    )
    assert kept == [
        ("trade", "ZZTEST", 10, -125, True),
        ("trade", "ZZTEST", -4, Decimal("79.98"), True),
        ("trade", "ZZTEST", Decimal("0.4"), -5, True),
        ("cash", None, 0, 5, True),
    ]
    assert len(result.transactions) == 4, "and each is still a transaction"
    assert result.warnings == []
    assert result.movements[0].trade_date.isoformat() == "2026-06-10"
    assert result.movements[0].account_key == result.transactions[0].account_key


def test_shares_that_arrive_with_a_value_and_no_cash_do_not_touch_the_cash():
    kept, result = moves(
        "DISTRIBUTION MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,,90,,,,1154.20",
        "TRANSFER OF ASSETS ACAT RECEIVE (ZZTEST) (Cash),ZZTEST,MADE UP CORP,,5,,,,60",
        "Contributions,,MADE UP PLAN FUND,,3.5,,,,50",
        "FEE,,MADE UP PLAN FUND,,-0.1,,,,-1.50",
    )
    assert kept == [
        ("split", "ZZTEST", 90, 0, True),
        ("in_kind", "ZZTEST", 5, 0, True),
        ("in_kind", None, Decimal("3.5"), 0, True),
        ("in_kind", None, Decimal("-0.1"), 0, True),
    ]
    # A plan's history has no symbol, so its own name for the fund goes with the row.
    assert result.movements[2].security_name == "MADE UP PLAN FUND"
    # The ledger is as it was: only the split is not a transaction.
    assert len(result.transactions) == 3


def test_the_dollar_figure_beside_shares_in_kind_is_kept_apart_from_the_cash():
    head = (
        "Run Date,Account,Account Number,Action,Symbol,Description,Type,Price,Quantity,"
        "Commission,Fees,Accrued Interest,Amount,Settlement Date\n"
    )
    row = "06/{},Example plan,Z99990002,{},{},{},Cash,{},{},,,,{},\n"
    result = parse_csv(
        head
        + row.format("09/2026", "Contributions", "", "MU GROWTH FD", "", 20, 220)
        + row.format("08/2026", "DISTRIBUTION SPLIT CORP", "ZZSPL", "SPLIT CORP", "", 18, 180)
        + row.format("05/2026", "YOU BOUGHT MADE UP", "ZZTEST", "MADE UP", 10, 5, -50)
        + row.format("04/2026", "TRANSFER OF ASSETS", "ZZTEST", "MADE UP", "", 5, "")
    )
    assert [(m.kind, m.cash, m.stated_value) for m in result.movements] == [
        ("in_kind", 0, 220),
        ("split", 0, None),
        ("trade", -50, None),
        ("in_kind", 0, None),
    ]


def test_shares_with_no_dollar_figure_are_a_movement_and_not_a_failure():
    kept, result = moves("TRANSFERRED FROM ANOTHER BROKER (ZZTEST),ZZTEST,MADE UP CORP,,5,,,,")
    assert kept == [("in_kind", "ZZTEST", 5, 0, True)]
    assert result.transactions == []
    assert result.warnings == [
        "1 row left out of the ledger: a stock split, shares moved without cash, "
        "or a gain on paper."
    ]


def test_money_market_shares_are_dollars():
    kept, _ = moves(
        "DIVIDEND RECEIVED MONEY MARKET (SPAXX) (Cash),SPAXX,MONEY MARKET,,,,,,5",
        "REINVESTMENT MONEY MARKET (SPAXX) (Cash),SPAXX**,MONEY MARKET,1,5,,,,-5",
        "TRANSFERRED FROM ANOTHER BROKER (ZZZXX),ZZZXX,ANY MONEY FUND,,40,,,,40",
    )
    # The dividend is five dollars, and putting it in the fund changes nothing.
    assert kept == [("cash", None, 0, 5, True), ("cash", None, 0, 40, True)]


def test_a_row_whose_figures_make_no_sense_is_kept_as_unreadable_and_said():
    kept, result = moves(
        "YOU BOUGHT MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,12.50,10,,,,-900",
        "YOU BOUGHT MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,12.50,ten,,,,-125",
        "YOU BOUGHT MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,12.50,10,,,,125",
    )
    assert [(k[2], k[3], k[4]) for k in kept] == [(0, 0, False)] * 3
    assert result.warnings == [
        "line 2: shares not kept: 10 at 12.50 does not come to 900",
        "line 3: shares not kept: the quantity 'ten' cannot be read as a number",
        "line 4: shares not kept: the shares and the cash move the same way",
    ]
    assert len(result.transactions) == 3


def test_a_bond_priced_per_hundred_and_the_cost_of_a_trade_are_not_mistakes():
    kept, result = moves(
        "YOU BOUGHT MADE UP BOND (ZZBOND) (Cash),ZZBOND,MADE UP BOND,98.5,1000,,,4.10,-989.10",
        "YOU SOLD MADE UP CORP (ZZTEST) (Cash),ZZTEST,MADE UP CORP,1,-30,6.95,,,23.05",
    )
    assert [k[4] for k in kept] == [True, True]
    assert result.warnings == []


def test_a_file_with_no_share_count_has_no_movements():
    assert parse_csv("Date,Description,Amount\n06/10/2026,LUNCH,-9\n").movements == []


def test_a_history_says_which_days_it_speaks_for():
    result = parse_csv(read_sample())
    # No range of its own, so its first and last rows, across every account in it.
    assert (result.covers.first_day, result.covers.last_day) == (date(2026, 8, 5), date(2026, 8, 24))
    assert result.covers.stated is False
    assert result.account_mask is None  # three accounts


def test_a_range_the_file_states_is_used_over_its_rows():
    text = read_sample().decode("utf-8-sig").lstrip()
    ranged = parse_csv('"Date Range : 07/01/2026-08/27/2026"\n' + text)
    assert (ranged.covers.first_day, ranged.covers.last_day) == (date(2026, 7, 1), date(2026, 8, 27))
    assert ranged.covers.stated is True


def test_a_row_that_could_not_be_read_still_counts_as_a_day_the_file_has():
    text = read_sample().decode("utf-8-sig").rstrip()
    row = "07/02/2026,Long Term Investment,Z11111111,Transfer,,No Description,Cash,,,USD,,,,,,,oops,"
    header, rest = text.lstrip().split("\n", 1)
    result = parse_csv("\n".join([header, row, rest]))
    assert any("line 2" in warning for warning in result.warnings)
    assert result.covers.first_day == date(2026, 7, 2)
