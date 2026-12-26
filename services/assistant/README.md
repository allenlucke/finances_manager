# services/assistant: asking your finances a question from inside the app

A small program that runs on your Mac, beside the app and not in Docker. When you press **Ask** in the
app, the API sends the question here, and this runs your own `claude` once to answer it (D-27).

It uses your own Claude Code sign-in and draws on your plan's limits. There is no API key.

## Setup, once

```bash
make mcp-token         # if you have not already: lets the finance tools reach the API
make assistant-token   # a secret shared by the API and this program, written to .env
make up                # the API reads both only at startup
```

Claude Code has to be installed and signed in (`claude auth login`). If `claude` is not on your PATH, the
copy inside the VS Code extension is used. `ASSISTANT_CLAUDE` in `.env` names a different one.

## Each time

```bash
make assistant         # leave it running; Ctrl-C stops it
```

`make doctor` says whether it is up and signed in.

## What it can and cannot do

It can read what the finance tools read. It cannot change anything, place an order, open a file, run a
command or look at the web. `tools.py` is the list, and a test fails when the MCP server gains a tool
that list does not name.

It listens on 127.0.0.1 only and refuses any other address. docs/SECURITY.md says what leaves the machine.

**It is for one person, on their own machine, with their own sign-in.** A second user, or hosting this
anywhere else, means switching to an API key first. D-27 says why.

## Development

```bash
make test-assistant    # or: cd services/assistant && uv run pytest -q
```

The tests put a stand-in `claude` in place of the real one, so they cost nothing and send nothing.
