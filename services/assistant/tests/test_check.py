import socket
import threading
import time

import pytest
import uvicorn

from finances_assistant import app as bridge
from finances_assistant import check, claude

TOKEN = "t" * 40


@pytest.fixture
def port():
    with socket.socket() as probe:
        probe.bind(("127.0.0.1", 0))
        return probe.getsockname()[1]


def test_signed_in_is_said_without_saying_who(fake):
    assert check.signed_in().startswith("ok ")
    assert "owner@" not in check.signed_in()

    fake.auth({"loggedIn": False, "authMethod": "none"})
    assert check.signed_in() == f"off {claude.NOT_SIGNED_IN}"


def test_a_bridge_that_is_not_there(port):
    assert "make assistant-token" in check.running(port, "")
    assert "not running" in check.running(port, TOKEN)


def test_a_bridge_that_is_there(fake, asker, port):
    server = uvicorn.Server(
        uvicorn.Config(bridge.create_app(TOKEN, asker), port=port, log_level="error")
    )
    running = threading.Thread(target=server.run, daemon=True)
    running.start()
    while not server.started:
        time.sleep(0.02)
    try:
        assert check.running(port, TOKEN).startswith("ok ")
        assert "older ASSISTANT_TOKEN" in check.running(port, "x" * 40)
    finally:
        server.should_exit = True
        running.join(timeout=10)
