"""Why a backtest was refused before it began, in a sentence (D-19).

FastAPI answers a request that does not fit its model with a list, not a sentence. The API reads
``detail`` only when it is a sentence, so every one of those reached the person as "The strategy
service refused the request." and nothing else.

Only the strategy endpoints are spoken for here. A statement upload's list can quote the file, and
the API gives those a fixed sentence on purpose.
"""

from __future__ import annotations

from fastapi import Request, Response
from fastapi.exception_handlers import request_validation_exception_handler
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

PATHS = ("/backtests", "/studies", "/strategies/evaluate")

_SENTENCES = {
    "symbol": "The symbol is not a US ticker. Only stocks and funds can be tested.",
    "timeframe": "Bars must be 1Min, 5Min, 15Min, 1Hour or 1Day.",
    "start": "The start date is not a date.",
    "end": "The end date is not a date.",
    "initial_cash": "Starting cash must be a number above zero.",
    "slippage_bps": "Slippage must be a number from 0 to 500 bps.",
    "commission_per_order": "Commission must be a number, zero or more.",
    "out_of_sample_fraction": "The part held out must be 0 or more and less than 1.",
}


def sentence(errors: list[dict]) -> str:
    said = []
    for error in errors:
        where = [str(part) for part in error.get("loc", ()) if part != "body"]
        name = where[-1] if where else ""
        if where[:1] == ["params"] and len(where) > 1:
            said.append(f"{name} must be a number.")
        else:
            said.append(_SENTENCES.get(name) or f"{name or 'The request'}: {error.get('msg')}.")
    return " ".join(dict.fromkeys(said))


async def explain_backtest_refusal(request: Request, exc: RequestValidationError) -> Response:
    if request.url.path not in PATHS:
        return await request_validation_exception_handler(request, exc)
    return JSONResponse(status_code=422, content={"detail": sentence(exc.errors())})
