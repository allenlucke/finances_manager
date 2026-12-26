import json
import threading
import time

import httpx
import pytest
import uvicorn
from fastapi.testclient import TestClient

from finances_assistant import app as bridge
from finances_assistant import claude
from test_claude import gone

TOKEN = "a-token-long-enough-to-be-accepted-here"
HEADERS = {"Authorization": f"Bearer {TOKEN}"}


@pytest.fixture
def client(fake, asker):
    return TestClient(bridge.create_app(TOKEN, asker))


@pytest.mark.parametrize("header", [{}, {"Authorization": "Bearer wrong"}, {"Authorization": "é"}])
def test_without_the_token_nothing_is_run(client, fake, header):
    encoded = {name: value.encode("latin-1") for name, value in header.items()}
    assert client.get("/status", headers=encoded).status_code == 401
    assert client.post("/ask", headers=encoded, json={"message": "Hello"}).status_code == 401
    assert not fake.was_asked


@pytest.mark.parametrize("token", ["", "short"])
def test_it_does_not_start_without_a_real_token(asker, token):
    with pytest.raises(SystemExit, match="make assistant-token"):
        bridge.create_app(token, asker)


@pytest.mark.parametrize("address", ["0.0.0.0", "::", "localhost", "192.168.1.5"])
def test_it_refuses_to_listen_anywhere_else(address):
    with pytest.raises(SystemExit, match="nowhere else"):
        bridge.bind_address(address)


def test_it_listens_on_loopback():
    assert bridge.bind_address(None) == "127.0.0.1"
    assert bridge.bind_address("127.0.0.1") == "127.0.0.1"


def test_an_answer_is_one_event_a_line(client):
    answer = client.post(
        "/ask", headers=HEADERS, json={"message": "TOOLS", "context": {"screen": "Dashboard"}}
    )

    events = [json.loads(line) for line in answer.text.splitlines()]
    kinds = [event["type"] for event in events if event["type"] != "ping"]
    assert kinds[0] == "started"
    assert kinds[-1] == "done"


def test_an_id_that_is_not_ours_is_refused(client, fake):
    body = {"message": "Hello", "conversation_id": "--dangerously-skip-permissions"}
    assert client.post("/ask", headers=HEADERS, json=body).status_code == 422
    assert not fake.was_asked


def test_status_says_which_thing_is_wrong(client, fake, monkeypatch):
    fake.auth({"loggedIn": False, "authMethod": "none"})
    assert client.get("/status", headers=HEADERS).json() == {
        "state": "not-signed-in",
        "message": claude.NOT_SIGNED_IN,
    }
    fake.auth({"loggedIn": True, "authMethod": "api_key"})
    assert client.get("/status", headers=HEADERS).json()["message"] == claude.WRONG_SIGN_IN

    fake.auth({"loggedIn": True, "authMethod": "claude.ai", "email": "owner@finances.invalid"})
    ready = client.get("/status", headers=HEADERS)
    assert ready.json() == {"state": "ready", "message": "Ready."}
    assert "invalid" not in ready.text

    monkeypatch.setenv("ASSISTANT_CLAUDE", "/nowhere/claude")
    assert client.get("/status", headers=HEADERS).json()["state"] == "no-claude"


def test_hanging_up_stops_claude(fake, asker):
    """A real server and a real connection: this is what the Stop button does."""
    app = bridge.create_app(TOKEN, asker)
    server = uvicorn.Server(uvicorn.Config(app, host="127.0.0.1", port=0, log_level="error"))
    thread = threading.Thread(target=server.run)
    thread.start()
    try:
        while not server.started:
            time.sleep(0.02)
        port = server.servers[0].sockets[0].getsockname()[1]
        url = f"http://127.0.0.1:{port}/ask"
        body = {"message": "HANG CHILDREN"}
        with httpx.stream("POST", url, headers=HEADERS, json=body, timeout=10) as answer:
            for line in answer.iter_lines():
                if "Thinking" in line:
                    break
        assert gone(fake.given["pid"], fake.given["child"])
    finally:
        server.should_exit = True
        thread.join(timeout=10)
