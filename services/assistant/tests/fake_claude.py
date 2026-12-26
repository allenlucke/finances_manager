"""A stand-in for the `claude` program: same flags in, same shape of stream out, nothing sent.

What it does is decided by a word in the question. What it was given is written to FAKE_RECORD,
which it finds beside itself because its environment is exactly what is being tested.
"""

import json
import os
import signal
import subprocess
import sys
import time
from pathlib import Path

HERE = Path(sys.argv[0]).resolve().parent
SESSION = "11111111-2222-3333-4444-555555555555"


def say(event):
    print(json.dumps(event), flush=True)


def block_start(kind):
    say({"type": "stream_event", "event": {"type": "content_block_start", "content_block": kind}})


def text(*parts):
    block_start({"type": "text", "text": ""})
    for part in parts:
        delta = {"type": "text_delta", "text": part}
        say({"type": "stream_event", "event": {"type": "content_block_delta", "delta": delta}})


def use(tool):
    block_start({"type": "tool_use", "name": tool})
    content = [{"type": "tool_use", "id": "t1", "name": tool, "input": {}}]
    say({"type": "assistant", "parent_tool_use_id": None, "message": {"content": content}})
    # A real tool result can be one very long line.
    result = [{"type": "tool_result", "tool_use_id": "t1", "content": "x" * 200_000}]
    say({"type": "user", "message": {"content": result}})


def result(said="", subtype="success", is_error=False, **more):
    say({"type": "result", "subtype": subtype, "is_error": is_error, "result": said, **more})


if sys.argv[1:3] == ["auth", "status"]:
    print((HERE / "auth.json").read_text())
    sys.exit(0)

asked = sys.stdin.read()
record = {
    "argv": sys.argv[1:],
    "env": dict(os.environ),
    "stdin": asked,
    "cwd": os.getcwd(),
    "pid": os.getpid(),
}
if "CHILDREN" in asked:
    record["child"] = subprocess.Popen(["sleep", "60"]).pid
(HERE / "record.json").write_text(json.dumps(record))

if "--resume" in sys.argv and "FORGOTTEN" in asked:
    result(
        subtype="error_during_execution",
        is_error=True,
        errors=["No conversation found with session ID"],
    )
    sys.exit(1)

state = "failed" if "NOTOOLS" in asked else "pending" if "PENDING" in asked else "connected"
servers = [{"name": "finances", "status": state}]
say({"type": "system", "subtype": "init", "session_id": SESSION, "mcp_servers": servers})

if "HANG" in asked:
    if "STUBBORN" in asked:
        signal.signal(signal.SIGTERM, signal.SIG_IGN)
    time.sleep(60)
elif "TOOLS" in asked:
    text("Let me look.")
    use("mcp__finances__list_accounts")
    use("mcp__finances__spending")
    use("mcp__finances__spending")
    text("You have ", "$12.34.")
    result("You have $12.34.")
elif "FORBIDDEN" in asked:
    use("mcp__finances__delete_transaction")
    text("I cannot do that.")
    result("I cannot do that.")
elif "SIGNEDOUT" in asked:
    result("Not logged in · Please run /login", is_error=True)
elif "LIMIT" in asked:
    result("You've hit your session limit · resets 3pm", is_error=True)
elif "TURNS" in asked:
    result(subtype="error_max_turns", is_error=True)
elif "CRASH" in asked:
    sys.exit(1)
elif "WHOLE" in asked:
    result("Only at the end.")
elif "RETRY" in asked:
    say({"type": "system", "subtype": "api_retry", "attempt": 1})
    print("not json", flush=True)
    text("ok")
    result("ok")
else:
    text("ok")
    result("ok")
