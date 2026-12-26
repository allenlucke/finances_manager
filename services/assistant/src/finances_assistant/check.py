"""What `make doctor` says about the assistant: one line for Claude Code, one for the bridge.

Each line begins with "ok" or "off". Neither says whose sign-in it is.
"""

from __future__ import annotations

import asyncio
import json
import os
import urllib.error
import urllib.request

from . import claude
from .app import DEFAULT_PORT, LOOPBACK


def signed_in() -> str:
    found = claude.find_claude()
    if found is None:
        return f"off {claude.NO_CLAUDE}"
    problem = asyncio.run(claude.sign_in(found))
    return f"off {problem}" if problem else f"ok Claude Code is signed in with a plan ({found})"


def running(port: int, token: str) -> str:
    if not token:
        return "off ASSISTANT_TOKEN blank: the Ask panel is off (make assistant-token)"
    where = f"{LOOPBACK}:{port}"
    request = urllib.request.Request(
        f"http://{where}/status", headers={"Authorization": f"Bearer {token}"}
    )
    # No proxy: this never leaves the machine, whatever HTTP_PROXY says.
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        with opener.open(request, timeout=20) as answer:
            json.load(answer)["state"]
    except urllib.error.HTTPError as refused:
        if refused.code == 401:
            return f"off the assistant on {where} has an older ASSISTANT_TOKEN: start it again"
        return f"off something on {where} answered {refused.code}; is it the assistant?"
    except (OSError, ValueError, KeyError, TypeError):
        return f"off the assistant is not running on {where} (make assistant)"
    return f"ok the assistant is running on {where}"


def main() -> None:
    port = int(os.environ.get("ASSISTANT_PORT") or DEFAULT_PORT)
    print(signed_in())
    print(running(port, os.environ.get("ASSISTANT_TOKEN", "").strip()))


if __name__ == "__main__":
    main()
