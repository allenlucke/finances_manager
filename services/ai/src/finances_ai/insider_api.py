"""What the watch of new insider filings asks for (M13l): the SEC's list, one filing, whether the
market is open that day, and what a share could be bought at just now.

The first two are 503 when no contact is set for the SEC, and the last when no provider is
configured. Nothing here remembers what it was asked.
"""

from __future__ import annotations

import logging
import os
from datetime import date
from typing import Annotated

from fastapi import APIRouter, HTTPException, Query

from finances_ai.insider_models import InsiderFiling, ListedFilings
from finances_ai.market.filings import FilingsOff, SecFilings, filings_from_env
from finances_ai.market.insider import newest, read_filing
from finances_ai.market.provider import (
    MarketDataError,
    MarketDataUnavailable,
    provider_from_env,
)
from finances_ai.market.sessions import OPEN_MINUTE, close_minute, moment
from finances_ai.market.trading_days import is_trading_day
from finances_ai.models import LiveQuotesResponse, MarketSession

logger = logging.getLogger(__name__)
router = APIRouter(prefix="/market")


def _reader() -> SecFilings:
    try:
        return filings_from_env(dict(os.environ))
    except FilingsOff as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc


@router.get("/insider/newest", response_model=ListedFilings)
def insider_newest() -> ListedFilings:
    """The Form 4 filings on the SEC's list of new ones. One request to the SEC."""
    answer = newest(_reader())
    if answer.outcome != "found":
        logger.warning("new insider filings: %s", answer.detail)
    return answer


@router.get("/insider/filing", response_model=InsiderFiling)
def insider_filing(
    cik: Annotated[int, Query(gt=0, lt=10**10)],
    accession: Annotated[str, Query(pattern=r"^\d{10}-\d{2}-\d{6}$")],
) -> InsiderFiling:
    """What one of them says. One request to the SEC."""
    answer = read_filing(_reader(), cik, accession)
    if answer.outcome != "found":
        logger.warning("insider filing: %s", answer.detail)
    return answer


@router.get("/session", response_model=MarketSession)
def market_session(day: date) -> MarketSession:
    """When the regular session begins and ends, by the calendar: nobody is asked."""
    if not is_trading_day(day):
        return MarketSession(day=day)
    return MarketSession(
        day=day, opens_at=moment(day, OPEN_MINUTE), closes_at=moment(day, close_minute(day))
    )


@router.get("/live-quotes", response_model=LiveQuotesResponse)
def live_quotes(
    symbols: str = Query(description="Comma-separated share tickers, e.g. AAPL,SPY"),
) -> LiveQuotesResponse:
    """The latest bid, ask and trade of each, with their times. One it does not have is left out."""
    wanted = [s for s in symbols.split(",") if s.strip()]
    if not wanted or len(wanted) > 200:
        raise HTTPException(status_code=422, detail="Give between 1 and 200 symbols")
    try:
        quotes = provider_from_env().live(wanted)
    except MarketDataUnavailable as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    except MarketDataError as exc:
        logger.warning("live quotes: %s", exc)
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    logger.info("live quotes asked=%d answered=%d", len(wanted), len(quotes))
    return LiveQuotesResponse(quotes=quotes)
