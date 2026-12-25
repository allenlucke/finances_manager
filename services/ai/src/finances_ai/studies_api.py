"""The study endpoints (D-19): one symbol per request, for the API to drive.

A study of one symbol reads years of bars and can take minutes, and a portfolio rule reads the
whole list at once, so nothing here is asked by a browser. The Java API asks for one symbol at a
time from a background thread and keeps each answer as it arrives.
"""

from __future__ import annotations

import logging

from fastapi import APIRouter, HTTPException

from finances_ai.market.backtest import BacktestError
from finances_ai.market.history import history_for
from finances_ai.market.provider import (
    MarketDataError,
    MarketDataUnavailable,
    provider_from_env,
)
from finances_ai.market.strategies import StrategyError, catalog_entry
from finances_ai.market.studies import run_study
from finances_ai.market.universe import UNIVERSES, universe_called
from finances_ai.models import BacktestResult, StudyRequest
from finances_ai.study_models import StudyUniverse

logger = logging.getLogger(__name__)
router = APIRouter()


@router.get("/studies/universes", response_model=list[StudyUniverse])
def study_universes() -> list[StudyUniverse]:
    """The fixed lists of symbols, when each was written down, and how. The first is the default."""
    return UNIVERSES


@router.post("/studies", response_model=BacktestResult)
def study_endpoint(request: StudyRequest) -> BacktestResult:
    """Run a day study on one symbol. 422 when it cannot be run as asked, 503 when no provider is
    configured, 502 with how far it got when the provider refused."""
    try:
        universe = universe_called(request.universe)
        history = history_for(
            provider_from_env(), together=catalog_entry(request.strategy).portfolio
        )
        result = run_study(request, history, universe)
    except MarketDataUnavailable as exc:
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    except MarketDataError as exc:
        logger.warning("study: %s", exc)
        raise HTTPException(status_code=502, detail=str(exc)) from exc
    except (BacktestError, StrategyError) as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc
    logger.info(
        "study provider=%s strategy=%s bars=%d requests=%d trades=%d",
        history.name,
        request.strategy,
        result.metrics.bars,
        history.requests,
        result.metrics.trades,
    )
    return result
