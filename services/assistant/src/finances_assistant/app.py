"""The bridge's two endpoints, on this machine only (D-27)."""

from __future__ import annotations

import json
import logging
import os
import re
import secrets
import time
from collections.abc import AsyncIterator
from contextlib import aclosing
from pathlib import Path
from typing import Annotated, Any

import uvicorn
from fastapi import Depends, FastAPI, Header, HTTPException
from fastapi.responses import StreamingResponse
from pydantic import BaseModel, Field, field_validator

from . import claude

log = logging.getLogger("finances_assistant")

LOOPBACK = "127.0.0.1"
DEFAULT_PORT = 8010
MINIMUM_TOKEN = 32
SIGN_IN_KEPT_SECONDS = 60.0
CONVERSATION_ID = re.compile(r"[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")


class Ask(BaseModel):
    conversation_id: str | None = None
    message: str = Field(min_length=1, max_length=4000)
    context: dict[str, Any] | None = None

    @field_validator("conversation_id")
    @classmethod
    def ours(cls, value: str | None) -> str | None:
        if value is not None and not CONVERSATION_ID.fullmatch(value):
            raise ValueError("not a conversation id")
        return value


def create_app(token: str, asker: claude.Asker) -> FastAPI:
    if len(token) < MINIMUM_TOKEN:
        raise SystemExit("ASSISTANT_TOKEN is not set. Run: make assistant-token")

    # No docs pages: nothing here is for a browser.
    app = FastAPI(title="finances assistant", docs_url=None, redoc_url=None, openapi_url=None)
    checked: dict[str, tuple[float, str | None]] = {}

    def authorized(authorization: Annotated[str, Header()] = "") -> None:
        presented = authorization.removeprefix("Bearer ").encode()
        if not secrets.compare_digest(presented, token.encode()):
            raise HTTPException(401, "The token is not the one the assistant was started with.")

    @app.get("/status", dependencies=[Depends(authorized)])
    async def status() -> dict[str, Any]:
        found = claude.find_claude()
        if found is None:
            return {"state": "no-claude", "message": claude.NO_CLAUDE}
        at, problem = checked.get(found, (0.0, None))
        # Only good news is kept. Somebody who has just signed in should not wait to be believed.
        if problem is not None or time.monotonic() - at > SIGN_IN_KEPT_SECONDS or not at:
            problem = await claude.sign_in(found)
            checked[found] = (time.monotonic(), problem)
        if problem is not None:
            return {"state": "not-signed-in", "message": problem}
        return {"state": "ready", "message": "Ready."}

    @app.post("/ask", dependencies=[Depends(authorized)])
    async def ask(request: Ask) -> StreamingResponse:
        async def lines() -> AsyncIterator[str]:
            # aclosing: when the caller hangs up, the child is stopped then and not whenever the
            # generator happens to be collected.
            async with aclosing(
                asker.ask(request.conversation_id, request.message, request.context)
            ) as events:
                async for event in events:
                    yield json.dumps(event, ensure_ascii=False) + "\n"

        return StreamingResponse(lines(), media_type="application/x-ndjson")

    return app


def bind_address(asked: str | None) -> str:
    """127.0.0.1, or a refusal. Anyone who reaches this port and has the token reads the ledger."""
    if asked and asked != LOOPBACK:
        raise SystemExit(
            f"ASSISTANT_BIND is {asked}. The assistant listens on {LOOPBACK} and nowhere else."
        )
    return LOOPBACK


def main() -> None:
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    host = bind_address(os.environ.get("ASSISTANT_BIND"))
    port = int(os.environ.get("ASSISTANT_PORT") or DEFAULT_PORT)
    for name in claude.ignored_credentials():
        log.warning("%s is set here. It is not passed on: questions use your own sign-in.", name)
    asker = claude.Asker(
        data=Path(os.environ.get("ASSISTANT_DATA") or claude.SERVICE / "data"),
        api_url=os.environ.get("API_URL") or "http://localhost:8080",
    )
    app = create_app(os.environ.get("ASSISTANT_TOKEN", "").strip(), asker)
    log.info("The assistant is listening on http://%s:%s. Ctrl-C stops it.", host, port)
    # The access log would be one line a poll. The shutdown wait is short because a question under
    # way holds its connection open for minutes.
    uvicorn.run(
        app,
        host=host,
        port=port,
        access_log=False,
        log_level="warning",
        timeout_graceful_shutdown=3,
    )


if __name__ == "__main__":
    main()
