"""FastAPI entrypoint for the AI service.

Internal network only. This service is never exposed to the browser and holds no credentials —
the Java API is the only client. See docs/ARCHITECTURE.md and docs/SECURITY.md.
"""

from __future__ import annotations

import logging
import os
from contextlib import asynccontextmanager
from datetime import UTC, date, datetime, timedelta
from decimal import Decimal
from typing import Annotated

from fastapi import FastAPI, File, HTTPException, Query, UploadFile
from fastapi.exceptions import RequestValidationError

from finances_ai import __version__
from finances_ai.categorize import categorize
from finances_ai.ingest import (
    OfxParseError,
    ParserNotFoundError,
    PdfParseError,
    PositionsParseError,
    parse_csv,
    parse_ofx,
    parse_pdf,
    parse_positions,
    registered_formats,
)
from finances_ai.ingest.common import AccountKeySecretMissing, account_key_secret
from finances_ai.insider_api import router as insider_router
from finances_ai.market import (
    CATALOG,
    TIMEFRAME_MINUTES,
    BacktestError,
    BrokerError,
    BrokerUnavailable,
    MarketDataError,
    MarketDataUnavailable,
    StrategyError,
    backtest_bars,
    broker_from_env,
    catalog_entry,
    closed_day,
    daily_closes,
    describe_second_source,
    evaluate,
    official_closes,
    provider_from_env,
    quotes_with_fallback,
    refuse_a_study,
    resolve_params,
    run_backtest,
    second_source_from_env,
)
from finances_ai.market.filings import filings_off
from finances_ai.market.options import options_off
from finances_ai.models import (
    BacktestRequest,
    BacktestResult,
    BrokerOrder,
    BrokerStatus,
    CategorizeRequest,
    CategorizeResponse,
    ClosesResponse,
    EvaluateRequest,
    EvaluateResult,
    MarketStatus,
    OfficialClosesResponse,
    OrderRequest,
    ParseResult,
    PositionsResult,
    QuotesResponse,
    StrategyInfo,
)
from finances_ai.occ import contract_name
from finances_ai.option_models import (
    OptionContractAnswer,
    OptionContracts,
    OptionExpirations,
    OptionKind,
    PaperAccount,
)
from finances_ai.refusals import explain_backtest_refusal
from finances_ai.studies_api import router as studies_router
from finances_ai.symbols_api import router as symbols_router

logger = logging.getLogger(__name__)


@asynccontextmanager
async def _require_secrets(_: FastAPI):
    # Refuse to start rather than derive weaker keys. The account ids the importer links rows by
    # are HMACs under ACCOUNT_KEY_SECRET; without it the only alternative is a bare hash of the
    # account number, which is the account number with extra steps. A container that will not
    # come up is visible in `docker ps`; a key that quietly leaks is not.
    account_key_secret()
    yield


app = FastAPI(
    title="finances-ai",
    version=__version__,
    description="Statement parsing and categorization for finances_manager",
    lifespan=_require_secrets,
)


app.include_router(studies_router)
app.include_router(symbols_router)
app.include_router(insider_router)
app.add_exception_handler(RequestValidationError, explain_backtest_refusal)


def _unavailable_without_secret(exc: AccountKeySecretMissing) -> HTTPException:
    logger.error("%s", exc)
    return HTTPException(status_code=503, detail=str(exc))


@app.get("/health")
def health() -> dict[str, str]:
    return {"status": "ok", "service": "finances-ai", "version": __version__}


@app.get("/formats")
def formats() -> dict[str, list[str]]:
    """Statement formats this service can currently parse."""
    return {
        "csv": registered_formats(),
        "ofx": ["ofx", "qfx"],
        "pdf": ["pdf"],
        "positions": ["fidelity_positions"],
    }


@app.post("/parse/csv", response_model=ParseResult)
async def parse_csv_endpoint(
    file: UploadFile = File(...),
    account_ref: str = Query(
        default="unknown", description="Opaque account identifier from the API"
    ),
) -> ParseResult:
    """Parse an uploaded CSV statement into normalized transactions.

    Never persists the file. The API service owns storage and retention (docs/SECURITY.md).
    """
    content = await file.read()
    try:
        # Checked before parsing, not only when a file happens to name an account: the answer to
        # "is this service configured" should not depend on which file was uploaded.
        account_key_secret()
        result = parse_csv(content, account_ref=account_ref)
    except ParserNotFoundError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    except AccountKeySecretMissing as exc:
        raise _unavailable_without_secret(exc) from exc

    # Row counts only. Never log descriptions, amounts, or account identifiers.
    logger.info(
        "parsed statement format=%s rows=%d warnings=%d",
        result.source_format,
        len(result.transactions),
        len(result.warnings),
    )
    return result


@app.post("/parse/ofx", response_model=ParseResult)
async def parse_ofx_endpoint(
    file: UploadFile = File(...),
    account_ref: str = Query(
        default="unknown", description="Opaque account identifier from the API"
    ),
) -> ParseResult:
    """Parse an uploaded OFX or QFX statement.

    Unlike CSV, these carry the institution's own transaction ids and a closing balance, so the API
    can both dedupe on a provider id and create a reconciliation checkpoint.

    Never persists the file. The API service owns storage and retention (docs/SECURITY.md).
    """
    content = await file.read()
    try:
        account_key_secret()
        result = parse_ofx(content, account_ref=account_ref)
    except OfxParseError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    except AccountKeySecretMissing as exc:
        raise _unavailable_without_secret(exc) from exc

    # Row counts only. Never log descriptions, amounts, or account identifiers.
    logger.info(
        "parsed statement format=%s rows=%d warnings=%d has_balance=%s",
        result.source_format,
        len(result.transactions),
        len(result.warnings),
        result.statement is not None and result.statement.closing_balance is not None,
    )
    return result


@app.post("/parse/pdf", response_model=ParseResult)
def parse_pdf_endpoint(
    file: UploadFile = File(...),
    account_ref: str = Query(
        default="unknown", description="Opaque account identifier from the API"
    ),
) -> ParseResult:
    """Parse an uploaded PDF statement (D-26).

    Judged by its first bytes and never by its name or the content type it was sent with. Not
    ``async`` like its neighbours: a long PDF is seconds of work, and on the event loop it would
    hold up every other request, the health check among them.

    Never persists the file. The API service owns storage and retention (docs/SECURITY.md).
    """
    content = file.file.read()
    try:
        account_key_secret()
        result = parse_pdf(content, account_ref=account_ref)
    except PdfParseError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    except AccountKeySecretMissing as exc:
        raise _unavailable_without_secret(exc) from exc

    # Counts only. The warnings themselves carry balances.
    logger.info(
        "parsed statement format=%s rows=%d warnings=%d",
        result.source_format,
        len(result.transactions),
        len(result.warnings),
    )
    return result


@app.post("/parse/positions", response_model=PositionsResult)
async def parse_positions_endpoint(file: UploadFile = File(...)) -> PositionsResult:
    """Parse a brokerage positions export into normalized holdings.

    A snapshot of what is held, not a history of money moving — so the result feeds holdings and
    cost basis (M4), never the transaction ledger.

    Takes no account_ref: a positions export spans the whole portfolio, and each row carries its own
    account. The API matches them by the masked number and the stable account key.
    """
    content = await file.read()
    try:
        account_key_secret()
        result = parse_positions(content)
    except PositionsParseError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    except AccountKeySecretMissing as exc:
        raise _unavailable_without_secret(exc) from exc

    # Counts only. Never log symbols, values, or account identifiers.
    logger.info(
        "parsed positions rows=%d accounts=%d warnings=%d",
        len(result.positions),
        len({position.account_key for position in result.positions}),
        len(result.warnings),
    )
    return result


@app.get("/market/status", response_model=MarketStatus)
def market_status() -> MarketStatus:
    """Which market-data provider is configured, if any, and where mutual funds are priced.
    Shown on the Markets screen."""
    try:
        name, detail = provider_from_env().name, None
    except MarketDataUnavailable as exc:
        name, detail = "none", str(exc)
    except MarketDataError as exc:
        name, detail = "misconfigured", str(exc)
    second = second_source_from_env(os.environ)
    return MarketStatus(
        provider=name,
        available=detail is None,
        detail=detail,
        fund_source=second.name if second else None,
        fund_source_detail=describe_second_source(second, primary_on=detail is None),
        filings_off=filings_off(dict(os.environ)),
        options_off=options_off(dict(os.environ)),
    )


@app.get("/market/quotes", response_model=QuotesResponse)
def market_quotes(
    symbols: str = Query(description="Comma-separated tickers, e.g. AAPL,MSFT"),
    second: str = Query(
        default="",
        description="Those that go to the second source if the provider has nothing, or are "
        "reported as not carried if there is no second source. "
        "The API decides: it remembers who answered last time, and this service remembers nothing.",
    ),
) -> QuotesResponse:
    """Latest price and previous close for each symbol (M7).

    503 with a sentence when no provider is configured — the API reads that as "market data is
    off", not as a fault — and 502 when the vendor refused or could not be reached. Symbols the
    vendor does not know come back as warnings, never as silent gaps. Trouble at the second source
    is a warning too, and the provider's prices still arrive.
    """
    wanted = [s for s in symbols.split(",") if s.strip()]
    if not wanted:
        raise HTTPException(status_code=422, detail="No symbols given")
    if len(wanted) > 200:
        raise HTTPException(status_code=422, detail="At most 200 symbols per request")
    provider = _provider_or_refuse()
    fallback = second_source_from_env(os.environ)
    try:
        quotes, warnings, not_carried = quotes_with_fallback(
            provider, fallback, wanted, second.split(",")
        )
    except MarketDataError as exc:
        logger.warning("market data: %s", exc)
        raise HTTPException(status_code=502, detail=str(exc)) from exc

    # Counts only, never symbols or prices: a watchlist says what someone is thinking of buying.
    logger.info(
        "quotes provider=%s asked=%d answered=%d closes=%d not_carried=%d",
        provider.name,
        len(wanted),
        len(quotes),
        sum(q.close_date is not None for q in quotes),
        len(not_carried),
    )
    return QuotesResponse(
        provider=provider.name,
        quotes=quotes,
        warnings=warnings,
        second_source=fallback.name if fallback else None,
        not_carried=not_carried,
        closed_day=closed_day(),
    )


@app.get("/market/official-closes", response_model=OfficialClosesResponse)
def market_official_closes(
    symbols: str = Query(description="Comma-separated share tickers, e.g. AAPL,MSFT"),
) -> OfficialClosesResponse:
    """What each share closed at on the last finished trading day, and the close before it.

    502 when it could not be asked, which says nothing about any symbol: the caller keeps the last
    trade it has. A share with no close that day is a warning.
    """
    wanted = [s for s in symbols.split(",") if s.strip()]
    if not wanted:
        raise HTTPException(status_code=422, detail="No symbols given")
    if len(wanted) > 200:
        raise HTTPException(status_code=422, detail="At most 200 symbols per request")
    provider = _provider_or_refuse()
    try:
        found = official_closes(provider, wanted)
    except MarketDataError as exc:
        logger.warning("official closes: %s", exc)
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    logger.info(
        "official closes provider=%s asked=%d answered=%d",
        provider.name,
        len(wanted),
        len(found.closes),
    )
    return found


@app.get("/market/closes", response_model=ClosesResponse)
def market_closes(
    # A ticker, or a crypto pair such as ZZC/USD.
    symbol: str = Query(
        pattern=r"^([A-Za-z0-9][A-Za-z0-9.\-]{0,15}|[A-Za-z0-9]{2,10}/[A-Za-z]{3,4})$"
    ),
    start: date = Query(description="First day, inclusive"),
    end: date = Query(description="Last day, inclusive"),
    second: bool = Query(
        default=True, description="Whether one of the second source's requests may be spent"
    ),
) -> ClosesResponse:
    """What one share closed at on each trading day in a range, unadjusted, oldest first.

    For pricing past holdings. A source that could not be asked is an outcome here and not a 502,
    because what the other source had is still worth keeping.
    """
    if end < start:
        raise HTTPException(status_code=422, detail="The end date is before the start date")
    provider = _provider_or_refuse()
    symbol = symbol.upper()
    found = daily_closes(
        provider, second_source_from_env(os.environ), symbol, start, end, may_ask_second=second
    )
    if found.outcome == "could_not_ask":
        logger.warning("closes: %s", found.detail)
    logger.info(
        "closes outcome=%s source=%s days=%d missing=%d",
        found.outcome,
        found.source,
        len(found.closes),
        len(found.missing),
    )
    return found


def _broker():
    try:
        return broker_from_env()
    except BrokerUnavailable as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    except BrokerError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


@app.get("/broker/status", response_model=BrokerStatus)
def broker_status() -> BrokerStatus:
    """Whether orders can be sent at all, to which broker, and whether the market is open."""
    try:
        return broker_from_env().status()
    except BrokerUnavailable as exc:
        return BrokerStatus(broker="none", available=False, detail=str(exc))
    except BrokerError as exc:
        return BrokerStatus(broker="misconfigured", available=False, detail=str(exc))


@app.post("/broker/orders", response_model=BrokerOrder)
def broker_submit(order: OrderRequest) -> BrokerOrder:
    """Send an order the API has already confirmed (M7b).

    Nothing here decides whether to send it. The person's confirmation, the daily cap and the kill
    switch are the API's, checked against its database before this is called. 503 when no broker
    is configured; 502 with the broker's own sentence when it refused.
    """
    try:
        result = _broker().submit(order)
    except BrokerError as exc:
        logger.warning("broker submit refused: %s", exc)
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    # The id and the outcome, never the symbol or the size.
    logger.info("order submitted broker=%s status=%s", result.broker, result.status)
    return result


@app.get("/broker/orders/{broker_order_id}", response_model=BrokerOrder)
def broker_lookup(broker_order_id: str) -> BrokerOrder:
    try:
        return _broker().lookup(broker_order_id)
    except BrokerError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


@app.delete("/broker/orders/{broker_order_id}", response_model=BrokerOrder)
def broker_cancel(broker_order_id: str) -> BrokerOrder:
    try:
        result = _broker().cancel(broker_order_id)
    except BrokerError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    logger.info("order cancelled broker=%s status=%s", result.broker, result.status)
    return result


Underlying = Annotated[str, Query(pattern=r"^[A-Z][A-Z0-9.\-]{0,15}$")]


@app.get("/broker/options/expirations", response_model=OptionExpirations)
def broker_option_expirations(underlying: Underlying, kind: OptionKind) -> OptionExpirations:
    """The days the share's calls, or its puts, expire on in the year ahead (M13f)."""
    try:
        return _broker().option_expirations(underlying, kind)
    except BrokerError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


@app.get("/broker/options/contracts", response_model=OptionContracts)
def broker_option_contracts(
    underlying: Underlying, kind: OptionKind, expires_on: date
) -> OptionContracts:
    """The strikes that can be traded for one expiration, lowest first."""
    try:
        return _broker().option_contracts(underlying, kind, expires_on)
    except BrokerError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


@app.get("/broker/options/contract", response_model=OptionContractAnswer)
def broker_option_contract(
    underlying: Underlying,
    kind: OptionKind,
    expires_on: date,
    strike: Annotated[Decimal, Query(gt=0, allow_inf_nan=False)],
) -> OptionContractAnswer:
    """One contract by what it is, in whatever state it is in. Null when the broker has none."""
    name = contract_name(underlying, expires_on, kind, strike)
    try:
        broker = _broker()
        return OptionContractAnswer(
            contract=broker.option_contract(name, underlying) if name else None
        )
    except BrokerError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


@app.get("/broker/paper-account", response_model=PaperAccount)
def broker_paper_account() -> PaperAccount:
    """What the paper account holds and may do with options. Never the person's own holdings."""
    try:
        return _broker().paper_account()
    except BrokerError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


@app.post("/categorize", response_model=CategorizeResponse)
def categorize_endpoint(request: CategorizeRequest) -> CategorizeResponse:
    """Suggest categories. Advisory only — the API decides what to persist."""
    return CategorizeResponse(
        suggestions=categorize(request.transactions, account_type=request.account_type)
    )


# --- Strategies and backtests (M7c, D-19) ---------------------------------------------------


@app.get("/strategies", response_model=list[StrategyInfo])
def strategy_catalog() -> list[StrategyInfo]:
    """The strategies this service knows, with their parameters, defaults and bounds."""
    return CATALOG


def _provider_or_refuse():
    try:
        return provider_from_env()
    except MarketDataUnavailable as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    except MarketDataError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


@app.post("/backtests", response_model=BacktestResult)
def backtest_endpoint(request: BacktestRequest) -> BacktestResult:
    """Run a strategy over history and report honestly (docs/DECISIONS.md D-19).

    422 for a request that cannot be run as asked — an unknown strategy, a parameter out of
    bounds, an intraday strategy on daily bars, too few bars; 503 when no market-data provider is
    configured; 502 when the vendor refused. The result's ``warnings`` are for the person.
    """
    if request.end < request.start:
        raise HTTPException(status_code=422, detail="The end date is before the start date")
    try:
        resolve_params(request.strategy, request.params)
        refuse_a_study(request.strategy)
        info = catalog_entry(request.strategy)
    except StrategyError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    if info.intraday and request.timeframe == "1Day":
        raise HTTPException(
            status_code=422,
            detail=f"{info.label} is an intraday strategy; choose a timeframe under a day.",
        )
    provider = _provider_or_refuse()
    try:
        history = backtest_bars(
            provider, request.symbol, request.timeframe, request.start, request.end
        )
    except MarketDataError as exc:
        logger.warning("bars: %s", exc)
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    try:
        result = run_backtest(request, history.bars, provider.name, history.notes)
    except (BacktestError, StrategyError) as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    logger.info(
        "backtest provider=%s strategy=%s bars=%d trades=%d",
        provider.name,
        request.strategy,
        len(history.bars),
        result.metrics.trades,
    )
    return result


@app.post("/strategies/evaluate", response_model=EvaluateResult)
def evaluate_endpoint(request: EvaluateRequest) -> EvaluateResult:
    """What a strategy says about the newest bars. The API turns a signal into a *draft* order
    for a person to confirm; nothing here trades."""
    try:
        resolve_params(request.strategy, request.params)
        refuse_a_study(request.strategy)
    except StrategyError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    provider = _provider_or_refuse()
    minutes = TIMEFRAME_MINUTES[request.timeframe]
    # Enough calendar to cover the lookback in session bars, plus nights, weekends and a holiday.
    sessions = request.lookback_bars if minutes is None else request.lookback_bars * minutes / 390
    now = datetime.now(UTC)
    since = now - timedelta(days=sessions * 1.6 + 4)
    try:
        bars = provider.bars(request.symbol, request.timeframe, since, now)
    except MarketDataError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    return evaluate(request, bars[-request.lookback_bars :], provider.name)
