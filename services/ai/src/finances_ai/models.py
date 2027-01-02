"""Shared wire models.

These types define the contract between the Java API and this service. Changing a field here is a
breaking change on both sides — update the Java DTOs in the same commit.
"""

from __future__ import annotations

from datetime import date, datetime
from decimal import Decimal
from enum import StrEnum
from typing import Literal

from pydantic import BaseModel, Field, model_validator

from finances_ai.occ import parse_contract
from finances_ai.study_models import StudyReport


class TransactionDirection(StrEnum):
    DEBIT = "debit"
    CREDIT = "credit"


class ParsedTransaction(BaseModel):
    """One normalized row extracted from a statement.

    Money is Decimal everywhere. Never float — see CLAUDE.md.
    """

    transaction_date: date
    posted_date: date | None = None
    description: str
    merchant: str | None = None
    # Enforced, not just described. The API's sign convention — net worth is a plain SUM because
    # every amount is a magnitude — is only true if nothing on the wire is negative, infinite or
    # NaN, and a description alone enforces nothing. ge rather than gt: the schema allows a
    # zero-amount row (a waived fee is a real line on a statement).
    amount: Decimal = Field(
        ge=0,
        max_digits=19,
        decimal_places=4,
        allow_inf_nan=False,
        description="Always a positive magnitude; direction carries the sign",
    )
    direction: TransactionDirection
    external_id: str | None = Field(
        default=None, description="Provider's own ID, when the source gives one"
    )
    # NOT read by the API, which computes the one identity itself (TransactionService.dedupeKey)
    # from the resolved account, the institution's id when there is one, and otherwise the date,
    # magnitude and description. Kept so the parser's output stands on its own for anyone else
    # reading it; two implementations in two languages drifted three ways before the API took it
    # over.
    dedupe_key: str = Field(description="Stable hash; informational, the API derives its own")
    # Set only for exports that cover several accounts in one file — a brokerage history or a
    # positions download. The API routes the row by these rather than by a single nominated
    # account. docs/SECURITY.md: the full number is never returned.
    account_mask: str | None = None
    account_key: str | None = None
    # The pre-2026-09-12 unsalted key, so the API can re-link an account created under it. One
    # release only; see finances_ai.ingest.common.legacy_account_hash.
    legacy_account_key: str | None = None
    account_name: str | None = Field(
        default=None,
        description="The institution's own name for the account, when the file states one.",
    )
    is_probable_transfer: bool = Field(
        default=False,
        description=(
            "The source file's own row type says this is a payment to the account — money moving "
            "between the user's own accounts — rather than a purchase. A HINT, not a decision: the "
            "parser reports what the file says and the API decides what it means."
        ),
    )
    is_probable_refund: bool = Field(
        default=False,
        description=(
            "The source file's own row type says refund or adjustment. Deliberately NOT folded "
            "into is_probable_transfer: a transfer is not spending and must stay "
            "uncategorizable, while "
            "a refund is negative spending and must be bookable against the category it refunds. "
            "One flag carrying both meanings forced every refund into the transfer path, where the "
            "database's CHECK constraint made it uncategorizable forever."
        ),
    )
    # The file's own word for the row — Chase's Type ("Sale", "Payment", "Return"), OFX's TRNTYPE
    # ("XFER"), a brokerage's Action — which is what the transfer and refund hints were read from.
    # This replaced `raw`, which echoed every column of every row verbatim behind a blocklist of
    # column names, was read by nothing on the Java side, and was the one place a cardholder's
    # address could ride along under whatever heading an issuer chose for it.
    source_type: str | None = Field(
        default=None, description="The source file's own row type, when it has one"
    )


class ParsedMovement(BaseModel):
    """What one row of a brokerage history did to the shares and the cash in its account.

    Beside the transactions and never instead of them. A split moves shares and no cash, so it is
    a movement and not a transaction; a purchase is both. The API walks holdings back through
    these to say what was owned on a past day.
    """

    trade_date: date
    description: str
    symbol: str | None = None
    # The file's own name for the security. A plan's history often has no symbol, only this.
    security_name: str | None = None
    quantity: Decimal = Field(
        default=Decimal(0),
        max_digits=28,
        decimal_places=8,
        allow_inf_nan=False,
        description="Signed: shares that came in, or went out. Zero when none moved.",
    )
    cash: Decimal = Field(
        default=Decimal(0),
        max_digits=19,
        decimal_places=4,
        allow_inf_nan=False,
        description=(
            "Signed: what the row did to the cash, money market shares included at a dollar "
            "each. Zero when shares moved in kind, whatever value the file put on them."
        ),
    )
    # The dollar figure beside shares that moved with no cash: a plan's contribution, a transfer in
    # kind. Nobody paid it from this account, so it is not cash, but it says what a share was worth.
    stated_value: Decimal | None = Field(
        default=None, gt=0, max_digits=19, decimal_places=4, allow_inf_nan=False
    )
    kind: Literal["trade", "split", "in_kind", "cash"]
    # False when the row moved something and the file's figures for it make no sense. Kept, because
    # a history with a hole in it must not be mistaken for a whole one.
    readable: bool = True
    # What a share changed hands at, from a file that lists it on the day of the trade. Only a
    # share-level history sends it: a brokerage's price column has bonds per hundred in it.
    price: Decimal | None = Field(
        default=None, gt=0, max_digits=19, decimal_places=6, allow_inf_nan=False
    )
    # The day the pay was, when shares were bought with it some days later.
    pay_date: date | None = None
    # What the row's dollars are to the account: put in or taken out, earned by it, or a cost. None
    # for a trade inside it, and for a file whose rows do not say.
    flow: Literal["put_in", "income", "fee"] | None = None
    # None when the file names no account. The rows are then the account's that somebody chose.
    account_mask: str | None = None
    account_key: str | None = None
    legacy_account_key: str | None = None
    account_name: str | None = None


class StatementSummary(BaseModel):
    """Reconciliation metadata, when the file carries it.

    A CSV export almost never does; OFX/QFX do. Present so the API can create a `statement`
    checkpoint and prove the imported rows add up to what the institution says.
    """

    period_start: date | None = None
    period_end: date | None = None
    # The balance the period STARTED from. Derived from a running-balance column (oldest row's
    # balance minus that row's own movement) or read from the file. Load-bearing for
    # reconciliation: without it the ledger can only be checked against the closing balance by
    # summing every transaction since the account opened, which is wrong for any account whose
    # history was not imported from day one — i.e. every real account, on its first import.
    opening_balance: Decimal | None = None
    closing_balance: Decimal | None = Field(
        default=None,
        description="Signed per the project convention: negative means owed.",
    )
    # Set only on a per-account summary from a multi-statement file, by the same key the file's
    # rows carry, so the API records the checkpoint against the account it resolved the rows to.
    account_key: str | None = None
    account_mask: str | None = None


class Coverage(BaseModel):
    """The days a brokerage history speaks for, first and last included.

    One range for the whole file and not one per account: an account with no row in a week the file
    covers was quiet that week, and that is not a gap.
    """

    first_day: date
    last_day: date
    stated: bool = Field(
        description="The file gives its own range. Otherwise these are its first and last rows."
    )


class ParseResult(BaseModel):
    source_format: str
    transactions: list[ParsedTransaction]
    warnings: list[str] = Field(default_factory=list)
    # The checkpoint for the account the caller nominated. None for a multi-account file.
    statement: StatementSummary | None = None
    # One checkpoint per account for a file holding several statements. Empty otherwise.
    statements: list[StatementSummary] = Field(default_factory=list)
    # Shares and cash moved, from a file that has a share count on its rows. Empty otherwise.
    movements: list[ParsedMovement] = Field(default_factory=list)
    # Rows whose shares were too few for the file to show, as they would have been kept if nobody
    # could read them. They are left out, and sent so that one an earlier import kept can go.
    rounded_to_zero: list[ParsedMovement] = Field(default_factory=list)
    # The last four of the one account the file says it is for, so the API can refuse a file sent to
    # another. None when the file does not say, or says more than one. Never more than four digits.
    account_mask: str | None = Field(default=None, pattern=r"^\d{4}$")
    # Set for a brokerage history, so a stretch between two files that nobody has can be named.
    covers: Coverage | None = None


class ParsedPosition(BaseModel):
    """One holding from a brokerage positions export.

    A position is a *snapshot*, not a money movement: quantity, price and cost basis at a moment in
    time. It must not be forced into the transaction model — docs/DOMAIN.md is explicit about that,
    and the project's debit/credit sign convention does not apply to a market value.
    """

    # docs/SECURITY.md: account numbers are stored masked unless there is a concrete reason.
    # The full number is deliberately never returned by the parser.
    account_mask: str = Field(description="Last four characters of the account number")
    account_key: str = Field(
        description=(
            "Stable keyed id derived from the full account number. Lets the API match a row to "
            "the same account on every re-import without ever handling the number itself."
        )
    )
    # See ParsedTransaction.legacy_account_key.
    legacy_account_key: str | None = None
    account_name: str | None = None

    symbol: str = Field(description="Ticker, with any footnote markers stripped")
    description: str | None = None

    # Cash and money-market rows carry a value but no quantity or price, so these are optional.
    quantity: Decimal | None = None
    last_price: Decimal | None = None
    current_value: Decimal
    cost_basis_total: Decimal | None = None
    average_cost_basis: Decimal | None = None
    total_gain_loss: Decimal | None = None

    is_cash: bool = Field(
        default=False,
        description=(
            "A cash or money-market sweep row rather than a security holding. Determined by the "
            "symbol, never by the export's Type column — that carries the account registration."
        ),
    )
    account_registration: str | None = Field(
        default=None, description="Cash or Margin, as the broker classifies the account."
    )


class PositionsResult(BaseModel):
    source_format: str
    as_of: date | None = None
    positions: list[ParsedPosition]
    warnings: list[str] = Field(default_factory=list)


class Quote(BaseModel):
    """One price for one symbol at one moment (M7).

    A price is money-adjacent, not money: it has no direction and never enters the ledger. Decimal
    all the same — it multiplies a share count into a market value that does.
    """

    symbol: str
    price: Decimal = Field(gt=0, allow_inf_nan=False)
    previous_close: Decimal | None = Field(default=None, allow_inf_nan=False)
    # When that close was, for what trades around the clock: the hour comes from the source. None
    # for the rest, which close when the exchange does.
    previous_close_at: datetime | None = None
    as_of: datetime
    # Set when this is a day's closing price and not a trade: a mutual fund has nothing else. The
    # screen then says "close of" that day, so it can never pass for a live price.
    close_date: date | None = None
    # "alpaca", "tiingo", "fake". Carried through to the row and the screen so a fake price can
    # never be mistaken for a real one.
    source: str


class LiveQuote(BaseModel):
    """What one share could be bought and sold at, and last traded at, each with its time (M13l).

    Null is a side nobody was quoting, or a price that was not there. It is never zero.
    """

    symbol: str
    bid: Decimal | None = None
    ask: Decimal | None = None
    quoted_at: datetime | None = None
    price: Decimal | None = None
    traded_at: datetime | None = None
    source: str
    # Whose quotes: "iex" is one exchange, which is what the free plan has.
    feed: str


class LiveQuotesResponse(BaseModel):
    """One the source does not have is not in the list."""

    quotes: list[LiveQuote]


class MarketSession(BaseModel):
    """One day's regular session in New York. Both are null on a day the market is shut."""

    day: date
    opens_at: datetime | None = None
    closes_at: datetime | None = None


class QuotesResponse(BaseModel):
    provider: str
    quotes: list[Quote]
    # One per symbol the provider could not price. A missing quote is never silent.
    warnings: list[str] = Field(default_factory=list)
    # The source asked for what the provider lacks, when there is one.
    second_source: str | None = None
    # Every source there is answered, and none has these. One that could not answer is a warning.
    not_carried: list[str] = Field(default_factory=list)
    # The newest trading day whose official close can be asked for (``/market/official-closes``).
    # From the calendar, so the API can tell whether it has that day's before asking for it.
    closed_day: date | None = None


class OfficialClose(BaseModel):
    """What one share closed at in the regular session, from every US exchange's trades."""

    symbol: str
    close: Decimal = Field(gt=0, allow_inf_nan=False)
    # The close before it. None across a split, or when there was none to compare with.
    previous_close: Decimal | None = Field(default=None, allow_inf_nan=False)
    source: str


class OfficialClosesResponse(BaseModel):
    day: date
    # When the exchange closed that day: 4:00 pm in New York, or 1:00 pm on a half day.
    as_of: datetime
    closes: list[OfficialClose]
    # One for each symbol with no close that day. Its last trade stands.
    warnings: list[str] = Field(default_factory=list)


class DailyClose(BaseModel):
    """What one share closed at on one trading day, unadjusted."""

    date: date
    close: Decimal = Field(gt=0, allow_inf_nan=False)
    # Shares after for each share before, on the first day priced in the new shares: 10 for a
    # ten-for-one split, 1 on an ordinary day. None when the source did not say.
    split_factor: Decimal | None = Field(default=None, gt=0, allow_inf_nan=False)
    source: str | None = None
    # When the day ended, for what trades around the clock and has no closing bell. None for the
    # rest: they close when the exchange does.
    closes_at: datetime | None = None


class ClosesResponse(BaseModel):
    """Daily closes, and what kind of answer this is. The last three outcomes are not one another:
    only ``not_carried`` says anything about the symbol."""

    symbol: str
    source: str | None = Field(description="Who had them; None when there are none")
    closes: list[DailyClose]
    outcome: Literal["found", "nothing_in_range", "not_carried", "could_not_ask"]
    # Days the market was open and no source had a price. Never filled in from a neighbour.
    missing: list[date] = Field(default_factory=list)
    # Whether this answer cost one of the second source's requests.
    second_asked: bool = False
    detail: str | None = Field(default=None, description="Why it could not be asked, in a sentence")


class MarketStatus(BaseModel):
    provider: str
    available: bool
    detail: str | None = None
    # Where mutual funds are priced, and a sentence saying so or naming the setting that would.
    fund_source: str | None = None
    fund_source_detail: str | None = None
    # Why company filings cannot be asked for, naming the setting. None when they can (M13c).
    filings_off: str | None = None
    # Why the options watch cannot ask, in a sentence. Null when it can.
    options_off: str | None = None


class OrderRequest(BaseModel):
    """An order the API has already confirmed and now wants sent (M7b).

    Everything that decides whether it SHOULD be sent — the person's confirmation, the daily cap,
    the kill switch — happened on the API side before this crosses the wire. ``client_order_id`` is
    the API's own id, so a retry after a timeout cannot place the same order twice.

    An option order (M13f) is the same request with a contract's name for its symbol. It is refused
    here too unless it is whole contracts at a limit, good for the day.
    """

    client_order_id: str = Field(min_length=1, max_length=48)
    symbol: str = Field(pattern=r"^([A-Z][A-Z0-9.\-]{0,15}|[A-Z][A-Z0-9]{0,5}\d{6}[CP]\d{8})$")
    side: str = Field(pattern=r"^(buy|sell)$")
    quantity: Decimal = Field(gt=0, allow_inf_nan=False)
    order_type: str = Field(default="market", pattern=r"^(market|limit)$")
    limit_price: Decimal | None = Field(default=None, gt=0, allow_inf_nan=False)
    time_in_force: str = Field(default="day", pattern=r"^(day|gtc)$")

    @model_validator(mode="after")
    def _an_option_is_whole_contracts_at_a_limit(self) -> OrderRequest:
        if parse_contract(self.symbol) is None:
            return self
        if self.order_type != "limit" or self.limit_price is None:
            raise ValueError("an option order needs a limit price")
        if self.quantity != self.quantity.to_integral_value():
            raise ValueError("an option order is for whole contracts")
        if self.time_in_force != "day":
            raise ValueError("an option order is good for the day only")
        return self


class BrokerOrder(BaseModel):
    """What the broker says about an order. Statuses are folded to the API's state machine:
    accepted, partially_filled, filled, cancelled, rejected, expired."""

    broker: str
    broker_order_id: str
    status: str
    broker_status: str | None = None
    submitted_at: datetime | None = None
    filled_at: datetime | None = None
    filled_quantity: Decimal = Decimal(0)
    filled_avg_price: Decimal | None = None


class BrokerStatus(BaseModel):
    broker: str
    available: bool
    paper: bool = True
    market_open: bool | None = None
    buying_power: Decimal | None = None
    portfolio_value: Decimal | None = None
    detail: str | None = None


class CategorySuggestion(BaseModel):
    dedupe_key: str
    category: str | None
    confidence: float = Field(ge=0.0, le=1.0)
    method: str = Field(
        description=(
            "rule | similarity | model — or none, when no tier had anything to say. Distinct from "
            "a rule that fired and decided on no category (a transfer): none means escalate."
        )
    )
    rationale: str | None = None
    is_transfer: bool = Field(
        default=False,
        description=(
            "True for card payments and account transfers. These are NOT expenses — counting them "
            "double-charges the budget. See docs/DOMAIN.md."
        ),
    )


class CategorizeRequest(BaseModel):
    transactions: list[ParsedTransaction]
    # The API's own account-type code (checking, credit_card, ...) for the account these rows
    # belong to, when it knows. The same words mean different things on different accounts —
    # "PAYMENT THANK YOU" is a card being paid on a card statement and merchant receipt text on
    # a checking one — and a rule that cannot see the account type has to guess.
    account_type: str | None = Field(
        default=None, description="checking | savings | credit_card | brokerage | loan | cash"
    )


class CategorizeResponse(BaseModel):
    suggestions: list[CategorySuggestion]


# --- Strategies and backtests (M7c, D-19) ---------------------------------------------------

TIMEFRAME_PATTERN = r"^(1Min|5Min|15Min|1Hour|1Day)$"


class Bar(BaseModel):
    """One OHLCV bar. Prices are Decimal for the same reason quotes are."""

    ts: datetime
    open: Decimal = Field(gt=0, allow_inf_nan=False)
    high: Decimal = Field(gt=0, allow_inf_nan=False)
    low: Decimal = Field(gt=0, allow_inf_nan=False)
    close: Decimal = Field(gt=0, allow_inf_nan=False)
    volume: int = 0


class StrategyOption(BaseModel):
    value: Decimal
    label: str


class StrategyParam(BaseModel):
    name: str
    label: str
    type: str = Field(pattern=r"^(int|decimal|choice)$")
    default: Decimal
    min: Decimal | None = None
    max: Decimal | None = None
    description: str
    # What a "choice" may be. Empty for a number.
    options: list[StrategyOption] = Field(default_factory=list)


class StrategyInfo(BaseModel):
    kind: str
    label: str
    description: str
    # True when the strategy only makes sense on intraday bars (it is flat by each close).
    intraday: bool
    # True when it runs as a study (POST /studies): years of bars, one symbol at a time, in the
    # background. It cannot be run by POST /backtests or switched on live.
    study: bool = False
    # The bars a study reads when it can read only one length. None: any of 1Min, 5Min and 15Min.
    timeframe: str | None = None
    # True when one run holds many symbols of the fixed list at once. Its symbol is only SPY, the
    # market it is shown beside, and it takes no list of symbols.
    portfolio: bool = False
    # The few funds a portfolio rule always trades, when they are part of the rule. It takes no
    # list then either. Empty for every other rule.
    funds: list[str] = Field(default_factory=list)
    # What to start with when nobody says. Whole shares of fifty names need more than one does.
    initial_cash: Decimal = Decimal("10000")
    params: list[StrategyParam]


class BacktestRequest(BaseModel):
    """A backtest as the API asks for it. Every assumption is a field, with a default that errs
    against the strategy: slippage on, commission zero only because most brokers charge none."""

    strategy: str = Field(min_length=1, max_length=40)
    params: dict[str, Decimal] = Field(default_factory=dict)
    symbol: str = Field(pattern=r"^[A-Z][A-Z0-9.\-]{0,15}$")
    timeframe: str = Field(pattern=TIMEFRAME_PATTERN)
    start: date
    end: date
    initial_cash: Decimal = Field(default=Decimal("10000"), gt=0, allow_inf_nan=False)
    slippage_bps: Decimal = Field(default=Decimal("5"), ge=0, le=500, allow_inf_nan=False)
    commission_per_order: Decimal = Field(default=Decimal("0"), ge=0, allow_inf_nan=False)
    # The last part of the period is held back and reported separately: a strategy that only
    # works on the bars it was tuned on shows itself here.
    out_of_sample_fraction: Decimal = Field(default=Decimal("0.3"), ge=0, lt=1)


class StudyRequest(BacktestRequest):
    # The key of a named list (``market/universe.py``). None: the default one.
    universe: str | None = Field(default=None, max_length=40)


class BacktestTrade(BaseModel):
    entered_at: datetime
    exited_at: datetime | None = None
    quantity: int
    entry_price: Decimal
    exit_price: Decimal | None = None
    pnl: Decimal | None = None
    return_pct: Decimal | None = None
    reason_in: str
    reason_out: str | None = None
    # Opened and closed in the same New York session, which a margin account answers for.
    same_day: bool = False


class BacktestMetrics(BaseModel):
    bars: int
    trades: int
    total_return_pct: Decimal
    # Buying at the first bar the strategy could have acted on and holding to the last close, with
    # the same slippage and commission. Always shown beside the strategy's return.
    benchmark_return_pct: Decimal
    max_drawdown_pct: Decimal
    win_rate_pct: Decimal | None = None
    profit_factor: Decimal | None = None
    avg_trade_pct: Decimal | None = None
    exposure_pct: Decimal
    # A dimensionless statistic, not money; the one float in this file.
    sharpe: float | None = None
    final_equity: Decimal
    day_trades: int


class EquityPoint(BaseModel):
    ts: datetime
    equity: Decimal


class BacktestResult(BaseModel):
    provider: str
    strategy: str
    # Numbers, and the name of the list a study ran on when that was not the default one.
    params: dict[str, Decimal | str]
    symbol: str
    timeframe: str
    start: date
    end: date
    metrics: BacktestMetrics
    in_sample: BacktestMetrics | None = None
    out_of_sample: BacktestMetrics | None = None
    equity_curve: list[EquityPoint]
    trades: list[BacktestTrade]
    # The honesty notes: fake bars, too few trades, buy-and-hold won, in-sample beat out-of-sample,
    # what trading within one day asks of an account. Never empty when any of them applies.
    warnings: list[str] = Field(default_factory=list)
    # Only from a day study: the edge beside its cost, and by calendar year.
    study: StudyReport | None = None


class EvaluateRequest(BaseModel):
    """ "What does this strategy say right now?" — for a live strategy that proposes drafts."""

    strategy: str = Field(min_length=1, max_length=40)
    params: dict[str, Decimal] = Field(default_factory=dict)
    symbol: str = Field(pattern=r"^[A-Z][A-Z0-9.\-]{0,15}$")
    timeframe: str = Field(pattern=TIMEFRAME_PATTERN)
    position: str = Field(default="flat", pattern=r"^(flat|long)$")
    lookback_bars: int = Field(default=300, ge=20, le=5000)


class EvaluateResult(BaseModel):
    provider: str
    symbol: str
    bars: int
    as_of: datetime | None = None
    last_close: Decimal | None = None
    # buy, sell, or nothing. A signal from one of the last three bars, newest first.
    action: str | None = None
    reason: str | None = None
    warnings: list[str] = Field(default_factory=list)
