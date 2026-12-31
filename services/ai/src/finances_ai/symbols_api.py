"""What is known about one symbol besides its price (M7, D-18), an address for each part.

Each part is asked for by itself so that one the plan does not cover, or one that is slow, costs the
others nothing. A source that could not be asked is an outcome of the answer and not a 502, as it is
for closing prices. 503 when no provider is configured.
"""

from __future__ import annotations

import logging
import os
from datetime import date
from decimal import Decimal
from typing import Annotated

from fastapi import APIRouter, HTTPException, Query

from finances_ai.market.closes import second_source_from_env
from finances_ai.market.filings import FilingsOff, filings_from_env
from finances_ai.market.options import OptionsOff, options_from_env
from finances_ai.market.profile import (
    Profile,
    profile_from_env,
    symbol_about,
    symbol_actions,
    symbol_dividends,
    symbol_news,
)
from finances_ai.market.provider import MarketDataError, MarketDataUnavailable
from finances_ai.option_models import OptionKind, OptionQuote
from finances_ai.symbol_models import (
    SymbolAbout,
    SymbolActions,
    SymbolAnswer,
    SymbolFilings,
    SymbolNews,
    SymbolOptions,
)

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/market/symbols")

_TICKER = r"[A-Za-z0-9][A-Za-z0-9.\-]{0,15}"
Ticker = Annotated[str, Query(pattern=rf"^{_TICKER}$")]
# A ticker, or a crypto pair such as ZZC/USD.
Symbol = Annotated[str, Query(pattern=rf"^({_TICKER}|[A-Za-z0-9]{{2,10}}/[A-Za-z]{{3,4}})$")]
Second = Annotated[
    bool, Query(description="Whether one of the second source's requests may be spent")
]


def _profile() -> Profile:
    try:
        return profile_from_env(dict(os.environ))
    except MarketDataUnavailable as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    except MarketDataError as exc:
        raise HTTPException(status_code=502, detail=str(exc)) from exc


def _logged(part: str, answer: SymbolAnswer | SymbolOptions) -> None:
    # Never the symbol: it says what someone is thinking of buying.
    if answer.outcome == "could_not_ask":
        logger.warning("symbol %s: %s", part, answer.detail)
    logger.info("symbol %s outcome=%s source=%s", part, answer.outcome, answer.source)


@router.get("/about", response_model=SymbolAbout)
def about(symbol: Symbol, second: Second = False) -> SymbolAbout:
    """Its name, where it is listed, and whether it can be traded."""
    source = second_source_from_env(dict(os.environ))
    answer = symbol_about(_profile(), source, symbol.upper(), second)
    _logged("about", answer)
    return answer


@router.get("/actions", response_model=SymbolActions)
def actions(symbol: Ticker, second: Second = False) -> SymbolActions:
    """Dividends and splits of the last five years. ``second`` for what the second source prices."""
    source = second_source_from_env(dict(os.environ))
    answer = symbol_actions(_profile(), source, symbol.upper(), second)
    _logged("actions", answer)
    return answer


@router.get("/dividends", response_model=SymbolActions)
def dividends(symbol: Ticker, since: date, second: Second = False) -> SymbolActions:
    """What it paid out since a day, however long ago (M13j). ``second`` asks the second source
    instead of the first, for when the first one's list has a hole in it."""
    source = second_source_from_env(dict(os.environ))
    answer = symbol_dividends(_profile(), source, symbol.upper(), since, second)
    _logged("dividends", answer)
    return answer


@router.get("/news", response_model=SymbolNews)
def news(symbol: Symbol) -> SymbolNews:
    """Headlines of the last thirty days: the words, who wrote them, when, and a link."""
    answer = symbol_news(_profile(), symbol.upper())
    _logged("news", answer)
    return answer


@router.get("/filings", response_model=SymbolFilings)
def filings(symbol: Ticker, since: date) -> SymbolFilings:
    """What the company filed with the SEC on or after a day. 503 when no contact is set (M13c)."""
    try:
        reader = filings_from_env(dict(os.environ))
    except FilingsOff as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    answer = reader.filings(symbol.upper(), since)
    _logged("filings", answer)
    return answer


@router.get("/filings/results", response_model=SymbolFilings)
def results_filings(symbol: Ticker, since: date, until: date) -> SymbolFilings:
    """The days a company reported results, years back, for studying them. ``since`` in the answer
    is how far back it got: later than was asked for means there is more. 503 with no contact."""
    if until < since:
        raise HTTPException(status_code=422, detail="The last day is before the first day")
    try:
        reader = filings_from_env(dict(os.environ))
    except FilingsOff as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    answer = reader.results(symbol.upper(), since, until)
    _logged("results filings", answer)
    return answer


@router.get("/options", response_model=SymbolOptions)
def options(
    symbol: Ticker,
    day: date,
    price: Annotated[Decimal, Query(gt=0, allow_inf_nan=False)],
) -> SymbolOptions:
    """What the share's options did on the session just over (M13e). ``price`` is the share's close
    that day, which the API has. 503 when no source of options is set up."""
    try:
        reader = options_from_env(dict(os.environ))
    except OptionsOff as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    answer = reader.summary(symbol.upper(), day, price)
    _logged("options", answer)
    return answer


@router.get("/options/quote", response_model=OptionQuote)
def option_quote(
    symbol: Ticker,
    kind: OptionKind,
    expires_on: date,
    strike: Annotated[Decimal, Query(gt=0, allow_inf_nan=False)],
) -> OptionQuote:
    """One contract's estimated bid and ask (M13f). 503 when no source of options is set up."""
    try:
        reader = options_from_env(dict(os.environ))
    except OptionsOff as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    return reader.quote(symbol.upper(), kind, expires_on, strike)
