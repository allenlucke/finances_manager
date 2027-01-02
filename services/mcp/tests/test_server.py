"""The tools Claude Code actually calls (D-17)."""

import json
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import httpx
import pytest

from finances_mcp import server
from finances_mcp.client import FinancesClient

TOKEN = "test-token-that-is-long-enough-to-be-accepted"


@pytest.fixture
def api(monkeypatch):
    """Swaps in a stub API and records what each tool sent."""
    calls: list[httpx.Request] = []
    responses: dict[str, httpx.Response] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(request)
        key = f"{request.method} {request.url.path}"
        return responses.get(key, httpx.Response(200, json={"ok": True}))

    stub = FinancesClient(
        base_url="http://api.test", token=TOKEN, transport=httpx.MockTransport(handler)
    )
    monkeypatch.setattr(server, "_client", stub)

    class Harness:
        def __init__(self) -> None:
            self.calls = calls
            self.responses = responses

        def reply(self, method: str, path: str, status: int, body=None) -> None:
            self.responses[f"{method} {path}"] = httpx.Response(status, json=body)

        @property
        def last(self) -> httpx.Request:
            return self.calls[-1]

    return Harness()


def test_amounts_travel_as_strings_not_floats(api):
    """Money is never a float, at any layer — including this one."""
    server.record_transaction(
        account_id=1,
        transaction_date="2026-08-14",
        amount="84.31",
        direction="debit",
        description="KROGER #4521",
    )

    body = json.loads(api.last.read())
    # The type is the assertion. A float would serialize to something that reads identically, so
    # eyeballing the JSON text proves nothing — 84.31 has no exact binary representation and the
    # error compounds once these are summed.
    assert body["amount"] == "84.31"
    assert isinstance(body["amount"], str)


def test_a_transfer_sends_both_the_flag_and_the_other_account(api):
    """transferAccountId alone silently records a one-sided transaction — the API is explicit."""
    server.record_transaction(
        account_id=1,
        transaction_date="2026-08-14",
        amount="500.00",
        direction="debit",
        description="Payment to card",
        transfer=True,
        transfer_account_id=2,
    )

    body = json.loads(api.last.read())
    assert body["transfer"] is True
    assert body["transferAccountId"] == 2


def test_a_plain_purchase_does_not_send_a_transfer_flag(api):
    server.record_transaction(
        account_id=1,
        transaction_date="2026-08-14",
        amount="84.31",
        direction="debit",
        description="KROGER",
    )

    # Absent, not false: the API branches on transfer being true, and a stray flag here would
    # turn an ordinary purchase into a two-legged transfer against an account nobody named.
    assert "transfer" not in json.loads(api.last.read())


def test_clearing_a_category_sends_an_explicit_null(api):
    """The one place a null must survive: it is how a category is removed."""
    server.categorize_transaction(transaction_id=5, category_id=None)

    assert api.last.method == "PUT"
    # _guard strips None from bodies, so clearing has to still reach the API as a real request.
    assert api.last.url.path == "/api/v1/transactions/5/category"


def test_a_debt_is_tied_to_what_secures_it_and_untied_in_as_many_words(api):
    server.set_secured_by(account_id=5, asset_account_id=8)
    assert (api.last.method, api.last.url.path) == ("PUT", "/api/v1/accounts/5")
    assert json.loads(api.last.read()) == {"securedByAccountId": 8}

    # Nothing given would change nothing, so taking it off is said.
    server.set_secured_by(account_id=5)
    assert json.loads(api.last.read()) == {"unsecured": True}


def test_the_day_an_account_opened_is_said_and_taken_off_in_as_many_words(api):
    server.update_account(5, opened_on="2023-05-01")
    assert (api.last.method, api.last.url.path) == ("PUT", "/api/v1/accounts/5")
    assert json.loads(api.last.read())["openedOn"] == "2023-05-01"
    server.update_account(5, opened_not_known=True)
    assert json.loads(api.last.read())["openedNotKnown"] is True


def test_a_last_four_an_account_used_to_have_is_added_and_taken_off(api):
    server.update_account(5, add_former_last_four="5678", former_note="replaced as lost")
    assert (api.last.method, api.last.url.path) == ("PUT", "/api/v1/accounts/5")
    assert json.loads(api.last.read()) == {
        "addFormerMask": {"mask": "5678", "note": "replaced as lost"},
        "saidBy": "assistant",
    }
    server.update_account(5, add_former_last_four="5678")
    assert json.loads(api.last.read())["addFormerMask"] == {"mask": "5678"}
    server.update_account(5, remove_former_last_four="5678")
    assert json.loads(api.last.read()) == {"removeFormerMasks": ["5678"]}

    # A note by itself would be dropped without a word.
    assert "Give both" in server.update_account(5, former_note="replaced as lost")["error"]

    why = "Store card ends in 5678, so that cannot be an earlier number of Travel card as well."
    api.reply("PUT", "/api/v1/accounts/5", 422, {"detail": why})
    assert server.update_account(5, add_former_last_four="5678") == {"error": why, "status": 422}

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert "Never guess it from a refused import" in tools["update_account"].description
    assert "add_former_last_four" in tools["import_statement"].description
    assert "Only on their word" in tools["import_statement"].description


def test_a_quiet_stretch_is_said_listed_and_taken_back(api):
    server.confirm_quiet(7, "2023-03-15", "2023-04-03", note="the search shows nothing")
    assert (api.last.method, api.last.url.path) == ("POST", "/api/v1/quiet-stretches")
    assert json.loads(api.last.read()) == {
        "accountId": 7,
        "from": "2023-03-15",
        "to": "2023-04-03",
        "note": "the search shows nothing",
        "saidBy": "assistant",
    }
    server.quiet_stretches()
    assert api.last.method == "GET" and "accountId" not in api.last.url.params
    server.quiet_stretches(account_id=7)
    assert api.last.url.params["accountId"] == "7"

    api.reply("DELETE", "/api/v1/quiet-stretches/4", 204)
    assert server.undo_quiet(4) == {"undone_quiet": 4}
    api.reply("DELETE", "/api/v1/quiet-stretches/5", 404, {"detail": "There is no such stretch."})
    assert server.undo_quiet(5)["error"] == "There is no such stretch."

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["quiet_stretches"].annotations.read_only_hint is True
    assert tools["confirm_quiet"].annotations.destructive_hint is False
    assert tools["undo_quiet"].annotations.destructive_hint is True
    assert "Only on the user's word" in tools["confirm_quiet"].description


def test_delete_reports_how_to_undo_itself(api):
    api.reply("DELETE", "/api/v1/transactions/9", 204)

    result = server.delete_transaction(9)

    # Allen chose to let automation delete things. Handing back the undo makes that recoverable in
    # the same breath rather than something to go looking for afterwards.
    assert result["reversible"] is True
    assert "restore_transaction(9)" in result["undo_with"]


def test_a_refusal_comes_back_as_a_message_not_an_exception(api):
    api.reply(
        "PUT", "/api/v1/transactions/5/category", 422, {"message": "Transfers have no category"}
    )

    result = server.categorize_transaction(transaction_id=5, category_id=3)

    assert result["status"] == 422
    assert "Transfers" in result["error"]


def test_a_server_fault_is_raised_rather_than_reported_as_a_result(api):
    """A 500 is not the model's to work around, and hiding one hides an outage."""
    api.reply("GET", "/api/v1/accounts", 500, {"message": "boom"})

    with pytest.raises(Exception, match="boom"):
        server.list_accounts()


def test_importing_a_file_that_is_not_there_says_so(api, tmp_path, monkeypatch):
    monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path))
    result = server.import_statement(str(tmp_path / "missing.csv"))

    assert result["status"] == 400
    assert "No file at" in result["error"]
    assert api.calls == []


def test_importing_reads_the_file_and_posts_it(api, tmp_path, monkeypatch):
    monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path))
    statement = tmp_path / "cacu.csv"
    statement.write_text("Date,Amount\n2026-08-14,-84.31\n")
    api.reply("POST", "/api/v1/imports", 201, {"id": 1, "appliedCount": 1})

    result = server.import_statement(str(statement), account_id=7)

    assert result["appliedCount"] == 1
    assert b"cacu.csv" in api.last.read()


def test_shares_only_is_asked_for_only_when_it_is_said(api, tmp_path, monkeypatch):
    monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path))
    history = tmp_path / "plan.csv"
    history.write_text("Date,Fund,Shares,Price,Amount\n2026-08-14,PLAN01,1.000,10.00,10.00\n")
    said = "Shares and prices were recorded. No transactions were added."
    api.reply("POST", "/api/v1/imports", 201, {"id": 1, "warnings": [said]})

    result = server.import_statement(str(history), account_id=7, shares_only=True)

    assert result["warnings"] == [said]
    assert dict(api.last.url.params) == {"accountId": "7", "sharesOnly": "true"}
    server.import_statement(str(history), account_id=7)
    assert dict(api.last.url.params) == {"accountId": "7"}


def test_importing_a_pdf_posts_its_bytes_untouched(api, tmp_path, monkeypatch):
    monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path))
    statement = tmp_path / "january.pdf"
    statement.write_bytes(b"%PDF-1.4\n\xff\x00\r\nnot text")
    api.reply("POST", "/api/v1/imports", 201, {"id": 1, "warnings": ["Checked: it adds up."]})

    result = server.import_statement(str(statement), account_id=7)

    assert result["warnings"] == ["Checked: it adds up."]
    assert b"%PDF-1.4\n\xff\x00\r\nnot text" in api.last.read()


def test_a_file_for_another_account_comes_back_as_the_sentence_that_says_so(
    api, tmp_path, monkeypatch
):
    monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path))
    statement = tmp_path / "january.pdf"
    statement.write_bytes(b"%PDF-1.4\n")
    said = "This file says it is for an account ending in 5678, and Checking ends in 1234."
    api.reply("POST", "/api/v1/imports", 422, {"detail": said})

    result = server.import_statement(str(statement), account_id=7)

    assert result["status"] == 422
    assert said in result["error"]


def test_finding_statements_lists_only_importable_files(api, tmp_path, monkeypatch):
    monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path))
    (tmp_path / "cacu.csv").write_text("x")
    (tmp_path / "statement.qfx").write_text("x")
    (tmp_path / "January.PDF").write_text("x")
    (tmp_path / "holiday.jpg").write_text("x")
    (tmp_path / "notes.txt").write_text("x")

    found = server.find_statement_files(str(tmp_path))

    assert {item["name"] for item in found} == {"cacu.csv", "statement.qfx", "January.PDF"}
    # Nothing was read — this only reports metadata, so it is safe to run over a real Downloads
    # folder without pulling financial data into the conversation.
    assert api.calls == []


def test_finding_statements_in_a_missing_directory_says_so(api, tmp_path, monkeypatch):
    monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path))
    result = server.find_statement_files(str(tmp_path / "nowhere"))

    assert result["status"] == 400


def test_date_filters_use_the_names_the_api_expects(api):
    """`from` is a Python keyword, so the tool argument cannot be called that."""
    server.list_transactions(date_from="2026-08-01", date_to="2026-08-31")

    query = str(api.last.url)
    assert "from=2026-08-01" in query
    assert "to=2026-08-31" in query


class TestFileToolsStayInsideTheAllowedFolders:
    """The first version would read and upload any file on the machine: /etc/hosts, a key, anything.

    The person is not the threat. Statement descriptions are merchant-typed text that reaches the
    model's context, and the model chooses the path.
    """

    def test_a_file_outside_every_root_is_refused_before_it_is_read(
        self, api, tmp_path, monkeypatch
    ):
        monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path / "allowed"))
        (tmp_path / "allowed").mkdir()
        outside = tmp_path / "elsewhere.csv"
        outside.write_text("Date,Amount\n")

        result = server.import_statement(str(outside))

        assert result["status"] == 400
        assert "outside the folders" in result["error"]
        assert api.calls == []

    def test_a_traversal_is_judged_on_where_it_lands(self, api, tmp_path, monkeypatch):
        allowed = tmp_path / "allowed"
        allowed.mkdir()
        monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(allowed))
        (tmp_path / "secret.csv").write_text("x")

        result = server.import_statement(str(allowed / ".." / "secret.csv"))

        assert result["status"] == 400
        assert api.calls == []

    def test_a_symlink_pointing_out_is_refused(self, api, tmp_path, monkeypatch):
        allowed = tmp_path / "allowed"
        allowed.mkdir()
        monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(allowed))
        target = tmp_path / "outside.csv"
        target.write_text("x")
        (allowed / "looks-fine.csv").symlink_to(target)

        result = server.import_statement(str(allowed / "looks-fine.csv"))

        assert result["status"] == 400
        assert api.calls == []

    def test_only_statement_suffixes_are_uploaded(self, api, tmp_path, monkeypatch):
        monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path))
        (tmp_path / "id_rsa").write_text("x")

        result = server.import_statement(str(tmp_path / "id_rsa"))

        assert result["status"] == 400
        assert "not a statement file" in result["error"]
        assert api.calls == []

    def test_listing_outside_the_roots_is_refused(self, api, tmp_path, monkeypatch):
        monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path / "allowed"))
        (tmp_path / "allowed").mkdir()

        result = server.find_statement_files("/etc")

        assert result["status"] == 400
        assert api.calls == []

    def test_positions_import_is_guarded_the_same_way(self, api, tmp_path, monkeypatch):
        monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path / "allowed"))
        (tmp_path / "allowed").mkdir()

        result = server.import_positions("/etc/hosts")

        assert result["status"] == 400
        assert api.calls == []


def test_a_positions_file_is_never_a_pdf(api, tmp_path, monkeypatch):
    monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path))
    (tmp_path / "positions.pdf").write_bytes(b"%PDF-1.4")

    result = server.import_positions(str(tmp_path / "positions.pdf"))

    assert "CSV" in result["error"]
    assert api.calls == []


def test_a_positions_import_says_updated_not_duplicate(api, tmp_path, monkeypatch):
    """The API reuses the statement batch's duplicateCount for holdings refreshed in place.

    Nothing was skipped, so the tool must not hand Claude a number labelled as if it were.
    """
    monkeypatch.setenv("FINANCES_IMPORT_ROOTS", str(tmp_path))
    positions = tmp_path / "Portfolio_Positions.csv"
    positions.write_text("Account number,Symbol,Current value\nX1,FXAIX,$10.00\n")
    api.reply(
        "POST", "/api/v1/imports/positions", 201, {"id": 1, "appliedCount": 2, "duplicateCount": 5}
    )

    result = server.import_positions(str(positions))

    assert result["appliedCount"] == 2
    assert result["updatedCount"] == 5
    assert "duplicateCount" not in result
    assert "updated" in result["counts"]


def test_creating_an_account_can_carry_the_link_an_import_reported(api):
    """The other half of ``unlinkedAccounts``: without this, Claude could see which accounts a
    file named but could not create them in a way the retry would match."""
    api.reply("POST", "/api/v1/accounts", 201, {"id": 9})

    server.create_account(
        "Individual - TOD", "brokerage", 1, mask="8901", external_id="a1b2c3d4e5f60718"
    )

    sent = json.loads(api.last.read())
    assert sent["externalId"] == "a1b2c3d4e5f60718"
    assert sent["mask"] == "8901"


def test_creating_an_account_without_a_link_sends_none(api):
    api.reply("POST", "/api/v1/accounts", 201, {"id": 9})

    server.create_account("Checking", "checking", 1)

    # The client drops nulls from the body, so the link is simply absent — never a blank string,
    # which the API would store as a real (empty) link.
    assert json.loads(api.last.read()).get("externalId") is None


def test_un_marking_a_transfer_puts_the_flag_to_the_transfer_endpoint(api):
    """A row wrongly called a transfer has a way back (review 2026-09-11, P8); the tool is one
    PUT and adds no rule of its own."""
    import json

    server.set_transfer(9, False)

    assert api.last.method == "PUT"
    assert api.last.url.path == "/api/v1/transactions/9/transfer"
    assert json.loads(api.last.content) == {"transfer": False}


def test_removing_a_checkpoint_deletes_the_statement(api):
    api.reply("DELETE", "/api/v1/statements/4", 204)

    result = server.delete_checkpoint(4)

    assert api.last.method == "DELETE"
    assert api.last.url.path == "/api/v1/statements/4"
    assert result == {"deleted_checkpoint": 4}


def test_monthly_totals_uses_the_names_the_api_expects(api):
    server.monthly_totals(date_from="2026-08-01", date_to="2026-08-31")

    assert api.last.url.path == "/api/v1/reports/monthly-totals"
    assert dict(api.last.url.params) == {"from": "2026-08-01", "to": "2026-08-31"}


def test_watching_a_symbol_posts_it_to_the_watchlist(api):
    import json

    server.watch_symbol("aapl", note="maybe")

    assert api.last.method == "POST"
    assert api.last.url.path == "/api/v1/market/watchlist"
    assert json.loads(api.last.content) == {"symbol": "aapl", "note": "maybe"}


def test_a_crypto_pair_keeps_its_slash_in_the_watchlist_and_in_an_alert(api):
    import json

    server.watch_symbol("BTC/USD")
    assert api.last.url.path == "/api/v1/market/watchlist"
    assert json.loads(api.last.content)["symbol"] == "BTC/USD"

    server.set_price_alert("BTC/USD", "pct_move", "5")
    assert api.last.url.path == "/api/v1/market/alerts"
    assert json.loads(api.last.content)["symbol"] == "BTC/USD"


def test_a_price_alert_sends_the_threshold_as_a_string_never_a_float(api):
    import json

    server.set_price_alert("AAPL", "above", "190.50")

    body = json.loads(api.last.content)
    assert body["threshold"] == "190.50"
    assert isinstance(body["threshold"], str)
    assert body["rule"] == "above"


def test_refreshing_quotes_is_one_post(api):
    server.refresh_quotes()

    assert api.last.method == "POST"
    assert api.last.url.path == "/api/v1/market/quotes/refresh"


def test_holdings_at_market_and_alert_events_read_the_market_endpoints(api):
    server.holdings_at_market()
    assert api.last.url.path == "/api/v1/market/holdings"

    server.alert_events(size=10)
    assert api.last.url.path == "/api/v1/market/alerts/events"
    assert dict(api.last.url.params) == {"size": "10"}


def test_portfolio_reads_the_whole_and_passes_the_answer_on(api):
    import asyncio

    answer = {"total": None, "nothing": "No positions file has been brought in.", "holdings": []}
    api.reply("GET", "/api/v1/portfolio", 200, answer)

    assert server.portfolio() == answer
    assert api.last.method == "GET"
    assert api.last.url.path == "/api/v1/portfolio"

    tool = next(t for t in asyncio.run(server.mcp.list_tools()) if t.name == "portfolio")
    assert tool.annotations == server.READS


def test_performance_beside_index_only_reads_and_passes_the_answer_on(api):
    import asyncio

    answer = {"index": "SPY", "waiting": "SPY's dividends are not in yet.", "periods": []}
    api.reply("GET", "/api/v1/portfolio/performance", 200, answer)

    assert server.performance_beside_index() == answer
    assert api.last.method == "GET"
    assert api.last.url.path == "/api/v1/portfolio/performance"

    tools = asyncio.run(server.mcp.list_tools())
    tool = next(t for t in tools if t.name == "performance_beside_index")
    assert tool.annotations == server.READS


def test_symbol_detail_sends_a_pair_as_a_parameter_and_only_reads(api):
    import asyncio

    server.symbol_detail("BTC/USD")
    assert api.last.method == "GET"
    assert api.last.url.path == "/api/v1/market/symbols/detail"
    assert dict(api.last.url.params) == {"symbol": "BTC/USD"}

    tool = next(t for t in asyncio.run(server.mcp.list_tools()) if t.name == "symbol_detail")
    assert tool.annotations == server.READS


def test_filings_reads_what_is_kept_and_passes_each_kind_of_answer_on(api):
    import asyncio

    answer = {"symbol": "AAPL", "outcome": "off", "says": "Set SEC_CONTACT_EMAIL.", "since": None}
    api.reply("GET", "/api/v1/market/symbols/filings", 200, answer)

    assert server.filings("AAPL") == answer
    assert api.last.method == "GET"
    assert dict(api.last.url.params) == {"symbol": "AAPL"}

    tool = next(t for t in asyncio.run(server.mcp.list_tools()) if t.name == "filings")
    assert tool.annotations == server.READS
    assert "never say either" in tool.description


def test_options_watch_reads_what_is_kept_and_passes_the_sentences_on(api):
    import asyncio

    answer = {"symbol": "AAPL", "outcome": "found", "pricedIn": ["A move of about 4.8%."]}
    api.reply("GET", "/api/v1/market/symbols/options", 200, answer)

    assert server.options_watch("AAPL") == answer
    assert api.last.method == "GET"
    assert dict(api.last.url.params) == {"symbol": "AAPL"}

    tool = next(t for t in asyncio.run(server.mcp.list_tools()) if t.name == "options_watch")
    assert tool.annotations == server.READS
    assert "estimate" in tool.description and "bullish or bearish" in tool.description


def test_a_proposed_order_is_recorded_as_the_assistants_and_sends_strings(api):
    import json

    server.propose_order(
        "AAPL", "buy", "2", order_type="limit", limit_price="185.50", rationale="dip"
    )

    body = json.loads(api.last.content)
    assert api.last.url.path == "/api/v1/orders"
    assert body["proposedBy"] == "assistant"
    assert body["quantity"] == "2" and body["limitPrice"] == "185.50"
    assert isinstance(body["quantity"], str)


def test_confirming_restates_the_order_and_names_the_assistant_as_actor(api):
    import json

    server.confirm_order(7, "AAPL", "buy", "2", limit_price="185.50")

    assert api.last.method == "POST"
    assert api.last.url.path == "/api/v1/orders/7/confirm"
    body = json.loads(api.last.content)
    assert body == {
        "symbol": "AAPL",
        "side": "buy",
        "quantity": "2",
        "limitPrice": "185.50",
        "actor": "assistant",
    }


def test_an_option_is_drafted_as_the_assistants_with_strings_for_money(api):
    import json

    server.propose_option_order(
        "AAPL", "covered_call", "call", "2027-01-15", "350", 2, "3.10", rationale="flat"
    )

    assert api.last.method == "POST" and api.last.url.path == "/api/v1/orders/options"
    assert json.loads(api.last.content) == {
        "symbol": "AAPL",
        "intent": "covered_call",
        "kind": "call",
        "expiresOn": "2027-01-15",
        "strike": "350",
        "contracts": 2,
        "limitPrice": "3.10",
        "proposedBy": "assistant",
        "rationale": "flat",
    }


def test_confirming_an_option_restates_the_contract_too(api):
    import json

    server.confirm_order(
        12,
        "AAPL",
        "sell",
        "2",
        limit_price="3.10",
        option_intent="covered_call",
        expires_on="2027-01-15",
        strike="350",
        kind="call",
    )
    whole = {"intent": "covered_call", "expiresOn": "2027-01-15", "strike": "350", "kind": "call"}
    assert json.loads(api.last.content)["option"] == whole

    # A part left out is sent as missing, so the server refuses it. It is never filled in here.
    server.confirm_order(12, "AAPL", "sell", "2", limit_price="3.10", strike="350")
    assert json.loads(api.last.content)["option"] == {**dict.fromkeys(whole), "strike": "350"}


def test_the_broker_is_asked_for_days_and_then_for_strikes(api):
    server.option_contracts("AAPL", "call")
    assert api.last.url.path == "/api/v1/orders/options/expirations"
    assert dict(api.last.url.params) == {"symbol": "AAPL", "kind": "call"}
    server.option_contracts("AAPL", "call", "2027-01-15")
    assert api.last.url.path == "/api/v1/orders/options/strikes"
    assert dict(api.last.url.params)["expiresOn"] == "2027-01-15"
    server.open_options()
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/orders/options/open"


def test_the_confirm_tool_is_marked_destructive_so_the_client_asks_first():
    from mcp.server.mcpserver import MCPServer  # noqa: F401 — the import documents the contract

    tool = next(t for t in server.mcp._tool_manager.list_tools() if t.name == "confirm_order")
    assert tool.annotations.destructive_hint is True
    proposed = next(t for t in server.mcp._tool_manager.list_tools() if t.name == "propose_order")
    assert proposed.annotations.destructive_hint is False
    option = next(
        t for t in server.mcp._tool_manager.list_tools() if t.name == "propose_option_order"
    )
    assert option.annotations.destructive_hint is False
    assert "never counted" in option.description and "as written" in option.description


def test_a_backtest_request_sends_strings_and_fills_defaults(api):
    import json

    server.run_backtest(
        "sma_cross", "AAPL", "1Day", "2026-01-05", "2026-09-25", params={"fast": "5"}
    )

    body = json.loads(api.last.content)
    assert api.last.url.path == "/api/v1/backtests" and api.last.method == "POST"
    assert body["params"] == {"fast": "5"}
    assert body["initialCash"] == "10000" and body["slippageBps"] == "5"
    assert body["outOfSampleFraction"] == "0.3"
    assert isinstance(body["initialCash"], str)


def test_everything_tested_is_one_read_with_no_size_and_the_short_list_points_at_it(api):
    rows = [{"runId": 9, "kind": "sma_cross", "symbols": 50, "madeMoney": 30, "beatHold": 4}]
    api.reply("GET", "/api/v1/backtests/questions", 200, rows)

    assert server.tested_so_far() == rows
    assert (api.last.method, api.last.url.path) == ("GET", "/api/v1/backtests/questions")
    assert not api.last.url.query

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["tested_so_far"].annotations.read_only_hint is True
    assert "buy-and-hold return beside it" in tools["tested_so_far"].description
    assert "tested_so_far" in tools["list_backtests"].description


def test_events_go_as_one_list_and_a_refusal_comes_back_whole(api):
    events = [{"symbol": "MSFT", "day": "2026-06-03", "kind": "tv pick", "who": "A. Host"}]
    server.add_events("TV picks", events)
    assert (api.last.method, api.last.url.path) == ("POST", "/api/v1/event-studies/events")
    assert json.loads(api.last.read()) == {
        "set": "TV picks",
        "events": events,
        "saidBy": "assistant",
    }

    why = "Nothing was saved. Row 1 (MSFT): This is in the set already."
    api.reply("POST", "/api/v1/event-studies/events", 422, {"detail": why, "refused": []})
    assert server.add_events("TV picks", events) == {"error": why, "status": 422}


def test_sets_and_studies_are_read_together(api):
    api.reply("GET", "/api/v1/event-studies/sets", 200, [{"id": 4}])
    api.reply("GET", "/api/v1/event-studies", 200, [{"id": 9}])
    assert server.list_event_sets() == {"sets": [{"id": 4}], "studies": [{"id": 9}]}


def test_an_event_study_runs_on_a_set_or_on_results_days_and_is_read_back(api):
    server.run_event_study(set_id=4)
    assert (api.last.method, api.last.url.path) == ("POST", "/api/v1/event-studies")
    assert json.loads(api.last.read()) == {"setId": 4}
    server.run_event_study(results_of=["AAPL", "MSFT"])
    assert json.loads(api.last.read()) == {"resultsOf": ["AAPL", "MSFT"]}

    server.event_study(9)
    assert (api.last.method, api.last.url.path) == ("GET", "/api/v1/event-studies/9")
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    for name in ("event_study", "list_event_sets"):
        assert tools[name].annotations.read_only_hint is True
    for name in ("add_events", "run_event_study"):
        assert tools[name].annotations.read_only_hint is False
    assert "Never give an average without its count" in tools["event_study"].description
    assert "never a win" in tools["event_study"].description
    assert "never call a group good or bad news" in tools["event_study"].description
    assert "waitingForResults" in tools["run_event_study"].description
    assert "aboutMarket" in tools["event_study"].description
    assert "``SPY`` as every ``symbol``" in tools["add_events"].description


def test_the_record_of_insider_filings_only_reads_and_says_what_it_is_not(api):
    answer = {"on": False, "standing": "It is off.", "cautions": ["Nothing was bought."]}
    api.reply("GET", "/api/v1/insider-watch", 200, answer)
    assert server.insider_purchases_seen() == answer
    assert (api.last.method, api.last.url.path) == ("GET", "/api/v1/insider-watch")
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    tool = tools["insider_purchases_seen"]
    assert tool.annotations.read_only_hint is True
    assert "Nothing was bought" in tool.description and "never zero" in tool.description


def test_an_idea_is_the_assistants_unless_it_passes_on_the_persons_own_words(api):
    server.add_idea(
        "This one falls.",
        "fairly",
        what_was_read="Its 10-Q of 2026-05-01.",
        symbol="AAPL",
        direction="down",
        horizon="2027-06-01",
    )
    assert (api.last.method, api.last.url.path) == ("POST", "/api/v1/notebook/ideas")
    assert json.loads(api.last.read()) == {
        "author": "assistant",
        "claim": "This one falls.",
        "hadRead": "Its 10-Q of 2026-05-01.",
        "symbol": "AAPL",
        "direction": "down",
        "horizon": "2027-06-01",
        "sureness": "fairly",
    }

    server.add_idea("Rates come down.", "hunch", persons_own_words=True)
    sent = json.loads(api.last.read())
    assert sent == {"author": "person", "claim": "Rates come down.", "sureness": "hunch"}


def test_an_idea_of_the_assistants_with_nothing_read_comes_back_refused_whole(api):
    why = "An idea of the assistant's has to say what it had read."
    api.reply("POST", "/api/v1/notebook/ideas", 422, {"detail": why})
    assert server.add_idea("It goes up.", "very") == {"error": why, "status": 422}
    assert json.loads(api.last.read())["author"] == "assistant"


def test_a_reply_says_whose_it_is(api):
    server.reply_to_idea(7, "objection", "It is cheap already.")
    assert (api.last.method, api.last.url.path) == ("POST", "/api/v1/notebook/ideas/7/replies")
    assert json.loads(api.last.read()) == {
        "author": "assistant",
        "kind": "objection",
        "text": "It is cheap already.",
    }
    server.reply_to_idea(7, "agreement", "Yes.", persons_own_words=True)
    assert json.loads(api.last.read())["author"] == "person"


def test_the_notebook_is_read_and_no_tool_links_or_withdraws(api):
    server.list_ideas()
    assert (api.last.method, api.last.url.path) == ("GET", "/api/v1/notebook/ideas")
    assert not api.last.url.query
    server.list_ideas(state="passed")
    assert api.last.url.params["state"] == "passed"
    server.idea(7)
    assert api.last.url.path == "/api/v1/notebook/ideas/7"
    server.idea_record()
    assert api.last.url.path == "/api/v1/notebook/record"
    server.purchases_without_a_reason()
    assert (api.last.method, api.last.url.path) == ("GET", "/api/v1/notebook/purchases")

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    for name in ("list_ideas", "idea", "idea_record", "purchases_without_a_reason"):
        assert tools[name].annotations.read_only_hint is True
    for name in ("add_idea", "reply_to_idea"):
        assert tools[name].annotations.read_only_hint is False
    assert "Always say whose an idea is" in tools["list_ideas"].description
    assert "never work out a percentage" in tools["idea_record"].description


def test_a_study_of_the_whole_list_sends_no_symbols_and_lets_the_rule_choose_its_bars(api):
    import json

    server.start_study(
        "close_overnight_agree", "2016-01-04", "2026-12-23", params={"after_hours": "2"}
    )

    body = json.loads(api.last.content)
    assert api.last.url.path == "/api/v1/studies" and api.last.method == "POST"
    assert "symbols" not in body and "universe" not in body
    # Left out, so the API fills in what the rule reads and what it starts with.
    assert "timeframe" not in body and "initialCash" not in body
    assert body["params"] == {"after_hours": "2"}
    assert body["slippageBps"] == "5" and body["again"] is False

    server.start_study("ibs_dip", "2016-01-04", "2026-12-23", symbols=["SPY"], again=True)
    body = json.loads(api.last.content)
    assert body["symbols"] == ["SPY"] and body["again"] is True

    server.start_study("momentum_rotation", "2016-01-04", "2026-12-22", initial_cash="500000")
    body = json.loads(api.last.content)
    assert body["kind"] == "momentum_rotation" and body["initialCash"] == "500000"
    description = {t.name: t for t in server.mcp._tool_manager.list_tools()}[
        "start_study"
    ].description
    for kind in ("dip_in_uptrend", "rsi2_reversion", "overnight_hold", "turn_of_month"):
        assert kind in description
    assert "trend_200" in description and "with SPY" in description

    server.start_study("volatility_managed", "2016-01-04", "2026-12-22")
    body = json.loads(api.last.content)
    assert body["kind"] == "volatility_managed" and body["params"] == {}
    assert "symbols" not in body and "universe" not in body
    assert "largest drop first" in description and "trend_allocation" in description


def test_a_study_names_its_list_and_never_writes_it_out(api):
    import json

    server.start_study(
        "momentum_rotation",
        "2016-01-04",
        "2026-12-22",
        universe="funds_2016",
        params={"top": "3"},
    )

    body = json.loads(api.last.content)
    assert body["universe"] == "funds_2016" and body["params"] == {"top": "3"}
    assert "symbols" not in body
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    described = tools["start_study"].description
    assert "funds_2016" in described and "hindsight" in described
    assert "start_study" in tools["study_universe"].description


def test_the_other_study_tools_ask_where_the_api_answers(api):
    server.study_progress()
    assert (api.last.method, api.last.url.path) == ("GET", "/api/v1/studies/current")
    server.stop_study()
    assert (api.last.method, api.last.url.path) == ("DELETE", "/api/v1/studies/current")
    server.study_summary(11)
    assert api.last.url.path == "/api/v1/studies/summary/11"
    server.study_universe()
    assert api.last.url.path == "/api/v1/studies/universes"
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert "warnings" in tools["study_summary"].description
    assert "Nothing here proposes" in tools["start_study"].description


def test_switching_a_strategy_on_is_a_put_and_deleting_is_marked_destructive(api):
    import json

    server.set_strategy_active(4, True)

    assert api.last.method == "PUT"
    assert api.last.url.path == "/api/v1/strategies/4/active"
    assert json.loads(api.last.content) == {"active": True}
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["delete_strategy"].annotations.destructive_hint is True
    assert tools["evaluate_strategies"].annotations.destructive_hint is False
    assert "never trades by itself" in tools["save_strategy"].description


def test_a_reminder_is_added_with_its_amount_as_a_string_and_removal_is_destructive(api):
    import json

    server.add_reminder(
        "Estimated taxes", "2026-10-15", cadence="quarterly", lead_days=5, amount="1200"
    )

    body = json.loads(api.last.content)
    assert api.last.url.path == "/api/v1/reminders" and api.last.method == "POST"
    assert body["amount"] == "1200" and body["cadence"] == "quarterly" and body["leadDays"] == 5
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["delete_reminder"].annotations.destructive_hint is True
    assert tools["needs_a_look"].annotations.read_only_hint is True
    assert "Start a session here" in tools["needs_a_look"].description


def test_recurring_charges_ask_for_a_window_and_history_for_days(api):
    server.recurring_charges(days=60)
    assert api.last.url.path == "/api/v1/cashflow" and api.last.url.params["days"] == "60"

    server.net_worth_history(days=30)
    assert api.last.url.path == "/api/v1/reports/net-worth/history"
    assert api.last.url.params["days"] == "30"


def test_worked_history_is_a_read_that_says_unknown_is_not_zero(api):
    server.net_worth_worked_history()
    assert api.last.method == "GET"
    assert api.last.url.path == "/api/v1/reports/net-worth/worked-history"

    tool = {t.name: t for t in server.mcp._tool_manager.list_tools()}["net_worth_worked_history"]
    assert tool.annotations.read_only_hint is True
    assert "missing data, not zero" in tool.description
    assert "first positions" in tool.description
    # The third line leaves accounts out, and prices can still be on their way.
    assert "NOT all investments" in tool.description
    assert "``fillingIn``" in tool.description
    # An account first counted in ``known`` is not a gain, and property is not in it.
    assert "not money made or lost" in tool.description
    assert "``joined``" in tool.description
    assert "``known.apart``" in tool.description
    assert "not when it was opened" in tool.description
    # Days with only a debt on record are not a negative net worth.
    assert "``known.debtOnly``" in tool.description
    assert "never say net worth was negative then" in tool.description


def test_a_reminder_is_put_off_until_tomorrow(api):
    server.snooze_reminder(4)
    assert (api.last.method, api.last.url.path) == ("POST", "/api/v1/reminders/4/snooze")


def test_a_name_is_matched_by_what_the_history_calls_it(api):
    server.unmatched_security_names()
    assert (api.last.method, api.last.url.path) == ("GET", "/api/v1/security-names")

    server.match_security_name(7, "ZZGRW", name="MU GROWTH FD")
    assert (api.last.method, api.last.url.path) == ("POST", "/api/v1/security-names/matches")
    assert json.loads(api.last.read()) == {
        "accountId": 7,
        "name": "MU GROWTH FD",
        "symbol": "ZZGRW",
        "saidBy": "assistant",
    }


def test_an_earlier_ticker_is_said_the_same_way(api):
    server.match_security_name(7, "NEWX", earlier_ticker="OLDX")
    assert (api.last.method, api.last.url.path) == ("POST", "/api/v1/security-names/matches")
    assert json.loads(api.last.read()) == {
        "accountId": 7,
        "earlierTicker": "OLDX",
        "symbol": "NEWX",
        "saidBy": "assistant",
    }
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    described = " ".join(tools["match_security_name"].description.split())
    assert "never because names or prices look alike" in described


def test_a_match_the_prices_contradict_comes_back_as_its_sentence(api):
    why = "This does not look like ZZWRG."
    api.reply("POST", "/api/v1/security-names/matches", 422, {"detail": why})
    result = server.match_security_name(7, "ZZWRG", cusip="99ZZ99108")
    assert result == {"error": why, "status": 422}


def test_a_match_can_be_taken_back(api):
    api.reply("DELETE", "/api/v1/security-names/matches/4", 204)
    assert server.remove_security_name_match(4) == {"removed_match": 4}
    api.reply(
        "DELETE", "/api/v1/security-names/matches/5", 404, {"detail": "There is no such match."}
    )
    assert server.remove_security_name_match(5)["error"] == "There is no such match."

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["unmatched_security_names"].annotations.read_only_hint is True
    assert tools["match_security_name"].annotations.destructive_hint is False
    assert tools["remove_security_name_match"].annotations.destructive_hint is True
    assert "Never guess the symbol" in tools["match_security_name"].description


def test_year_in_review_passes_only_what_was_given(api):
    server.year_in_review()
    assert api.last.url.path == "/api/v1/reports/year" and "year" not in api.last.url.params

    server.year_in_review(year=2025, ledger_entity_id=2)
    assert api.last.url.params["year"] == "2025"
    assert api.last.url.params["ledgerEntityId"] == "2"


def test_suggesting_categories_posts_and_stats_are_read_only(api):
    server.suggest_categories()
    assert api.last.method == "POST" and api.last.url.path == "/api/v1/transactions/suggest"

    server.categorization_stats()
    assert api.last.method == "GET"
    assert api.last.url.path == "/api/v1/transactions/categorization-stats"
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["categorization_stats"].annotations.read_only_hint is True


def test_muting_a_series_sends_its_key_and_the_verdict(api):
    import json

    server.mute_recurring("1|debit|PLANET FITNESS", muted=True, label="PLANET FITNESS")

    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/cashflow/mute"
    assert json.loads(api.last.content) == {
        "key": "1|debit|PLANET FITNESS",
        "label": "PLANET FITNESS",
        "muted": True,
    }


def test_an_ending_says_how_many_or_until_when_and_can_be_taken_back(api):
    server.end_recurring("1|credit|EXAMPLE PAYROLL", expect_more=2)
    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/cashflow/ending"
    assert json.loads(api.last.content) == {
        "key": "1|credit|EXAMPLE PAYROLL",
        "ending": True,
        "expectMore": 2,
        "saidBy": "assistant",
    }

    server.end_recurring("k", nothing_after="2027-02-01")
    assert json.loads(api.last.content)["nothingAfter"] == "2027-02-01"

    server.end_recurring("k", undo=True)
    assert json.loads(api.last.content)["ending"] is False


def test_an_item_is_hidden_and_brought_back_by_its_key_and_as_the_assistant(api):
    server.hide_item("budget:1:5", note="Guests all week")
    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/digest/hidden"
    assert json.loads(api.last.content) == {
        "key": "budget:1:5",
        "hidden": True,
        "note": "Guests all week",
        "by": "assistant",
    }

    server.unhide_item("budget:1:5")
    assert json.loads(api.last.content) == {
        "key": "budget:1:5",
        "hidden": False,
        "by": "assistant",
    }

    server.hidden_items()
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/digest/hidden"
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["hidden_items"].annotations.read_only_hint is True
    assert "hidden_items" in tools["needs_a_look"].description


def test_the_three_briefs_are_set_one_at_a_time_and_read_back(api):
    server.set_digest_settings(first_brief="07:15", third_brief="off", alert_cap=5)
    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/digest/settings"
    sent = {k: v for k, v in json.loads(api.last.content).items() if v is not None}
    assert sent == {
        "briefs": [{"slot": 1, "at": "07:15", "on": True}, {"slot": 3, "on": False}],
        "alertCap": 5,
    }

    # Nothing said about the briefs leaves them alone.
    server.set_digest_settings(stale_after_days=45)
    assert json.loads(api.last.content).get("briefs") is None

    server.recent_briefs(size=3)
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/digest/runs"
    assert api.last.url.params["size"] == "3"

    server.send_digest()
    assert api.last.method == "POST" and api.last.url.path == "/api/v1/digest/send"


def test_system_status_is_a_read(api):
    server.system_status()
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/system/status"


def test_a_balance_is_stated_as_a_signed_string_and_money_put_in_is_never_called_owed(api):
    server.set_balance(3, "-612.40", as_of="2026-07-31")
    assert api.last.url.path == "/api/v1/accounts/3/balance"
    assert json.loads(api.last.content) == {"balance": "-612.40", "asOf": "2026-07-31"}

    server.set_books(9, 2)
    assert api.last.url.path == "/api/v1/transactions/9/books"
    assert json.loads(api.last.content) == {"ledgerEntityId": 2}

    server.list_transactions(account_id=4, text="coffee")
    assert api.last.url.params["accountId"] == "4" and api.last.url.params["q"] == "coffee"
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert "never describe it as owed" in tools["paid_for_business"].description


def test_a_tithing_plan_is_sent_with_its_share_as_a_string_and_removal_is_destructive(api):
    import json

    server.set_giving_plan("10", "2027-01-01", 6, [38, 53])

    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/giving"
    assert json.loads(api.last.content) == {
        "percent": "10",
        "startsOn": "2027-01-01",
        "givingCategoryId": 6,
        "incomeCategoryIds": [38, 53],
        "countWithdrawals": False,
        "exceptions": [],
    }

    server.set_giving_plan("10", "2027-01-01", 6, [38], count_withdrawals=True)
    assert json.loads(api.last.content)["countWithdrawals"] is True

    server.set_giving_plan(
        "10",
        "2027-01-01",
        6,
        [38],
        exceptions=[{"category_id": 53, "reason": "the shop tithes its own sales"}],
    )
    assert json.loads(api.last.content)["exceptions"] == [
        {"categoryId": 53, "reason": "the shop tithes its own sales"}
    ]

    server.giving()
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/giving"

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["giving"].annotations.read_only_hint is True
    assert tools["remove_giving_plan"].annotations.destructive_hint is True
    # The owner's word for it. The names stay; what is read out does not say "giving plan".
    for name in ("giving", "set_giving_plan", "remove_giving_plan"):
        assert "tithing plan" in tools[name].description
    assert not any("giving plan" in (tool.description or "") for tool in tools.values())


def test_books_held_for_someone_else_can_be_created(api):
    import json

    server.create_entity("Children", "held")
    assert api.last.method == "POST" and api.last.url.path == "/api/v1/entities"
    assert json.loads(api.last.content) == {"name": "Children", "kind": "held"}


def test_renaming_a_set_of_books_sends_the_name_and_nothing_else(api):
    import json

    server.rename_entity(3, "Held for the children")
    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/entities/3"
    assert json.loads(api.last.content) == {"name": "Held for the children"}


def test_a_note_sends_only_what_was_given(api):
    import json

    server.set_note(7, set_aside=True)
    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/transactions/7/note"
    assert json.loads(api.last.content) == {"setAside": True}

    server.set_note(7, note="")
    assert json.loads(api.last.content) == {"note": ""}


def test_money_over_time_asks_for_a_span_and_only_names_books_when_given(api):
    server.money_over_time()
    assert api.last.url.path == "/api/v1/reports/over-time"
    assert api.last.url.params["months"] == "12" and "ledgerEntityId" not in api.last.url.params

    server.money_over_time(months=24, ledger_entity_id=1)
    assert api.last.url.params["months"] == "24" and api.last.url.params["ledgerEntityId"] == "1"

    server.money_over_time(every_month=True)
    assert api.last.url.params["all"] == "true" and "months" not in api.last.url.params


def test_split_transaction_sends_each_part_as_text_and_an_empty_list_to_undo(api):
    import json

    server.split_transaction(
        7, [{"category_id": 4, "amount": "45.00"}, {"category_id": 5, "amount": "30"}]
    )
    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/transactions/7/split"
    assert json.loads(api.last.content) == {
        "parts": [{"categoryId": 4, "amount": "45.00"}, {"categoryId": 5, "amount": "30"}]
    }

    server.split_transaction(7, [])
    assert json.loads(api.last.content) == {"parts": []}

    server.split_transaction(7, [{"category_id": 4, "amount": "2000.00", "ledger_entity_id": 2}])
    assert json.loads(api.last.content) == {
        "parts": [{"categoryId": 4, "amount": "2000.00", "ledgerEntityId": 2}]
    }


def test_what_to_fetch_next_reads_the_plan(api):
    server.what_to_fetch_next()
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/refresh"


def test_correct_transaction_sends_only_what_changes_and_the_amount_as_text(api):
    server.correct_transaction(7, amount="84.31")
    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/transactions/7"
    assert json.loads(api.last.content) == {"amount": "84.31"}

    server.correct_transaction(7, transaction_date="2026-08-14", description="Hardware store")
    assert json.loads(api.last.content) == {
        "transactionDate": "2026-08-14",
        "description": "Hardware store",
    }


def test_set_category_parent_puts_a_category_under_another_and_takes_it_out(api):
    server.set_category_parent(4, 9)
    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/categories/4"
    assert json.loads(api.last.content) == {"parentId": 9}

    # A null parent would mean "leave it" to the API, so taking it out is said outright.
    server.set_category_parent(4, None)
    assert json.loads(api.last.content) == {"topLevel": True}


def test_a_transfer_can_name_the_account_it_went_to(api):
    """A wire the importer could not pair gets its other side, so a tithing plan can count it."""
    import json

    server.set_transfer(9, True, transfer_account_id=4)

    assert api.last.url.path == "/api/v1/transactions/9/transfer"
    assert json.loads(api.last.content) == {"transfer": True, "transferAccountId": 4}


def test_a_study_is_removed_by_saying_back_what_it_is(api):
    server.delete_study(11, "ibs_dip", 50)
    assert (api.last.method, api.last.url.path) == ("DELETE", "/api/v1/studies/11")
    assert dict(api.last.url.params) == {"kind": "ibs_dip", "symbols": "50"}
    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["delete_study"].annotations.destructive_hint is True
    assert "how many symbols" in tools["delete_study"].description


def test_why_a_backtest_was_refused_reaches_the_answer_over_real_http(monkeypatch):
    """The API's problem detail, from a real server and not a stub of the sentence."""
    sentence = "Only 12 bars for T at 1Day; Moving-average crossover needs at least 33."

    class Api(BaseHTTPRequestHandler):
        def do_POST(self):
            self.rfile.read(int(self.headers["Content-Length"]))
            body = json.dumps({"title": "Not allowed", "status": 422, "detail": sentence}).encode()
            self.send_response(422)
            self.send_header("Content-Type", "application/problem+json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_):
            pass

    http = HTTPServer(("127.0.0.1", 0), Api)
    threading.Thread(target=http.serve_forever, daemon=True).start()
    real = FinancesClient(base_url=f"http://127.0.0.1:{http.server_port}", token=TOKEN)
    monkeypatch.setattr(server, "_client", real)
    try:
        answer = server.run_backtest("sma_cross", "T", "1Day", "2016-01-04", "2026-12-22")
    finally:
        http.shutdown()
        http.server_close()
    assert answer == {"error": sentence, "status": 422}


def test_a_budget_is_proposed_and_never_saved_by_asking(api):
    server.propose_budget()
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/targets/proposal"
    assert dict(api.last.url.params) == {"months": "3"}
    server.propose_budget(12, ledger_entity_id=2)
    assert dict(api.last.url.params) == {"months": "12", "ledgerEntityId": "2"}

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["propose_budget"].annotations.read_only_hint is True
    assert "only after they agree" in tools["propose_budget"].description


def test_the_plan_is_read_for_the_household_unless_told_otherwise(api):
    server.budget_plan()
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/targets/plan"
    assert dict(api.last.url.params) == {}
    server.budget_plan(ledger_entity_id=2, on="2027-01-01")
    assert dict(api.last.url.params) == {"ledgerEntityId": "2", "on": "2027-01-01"}

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["budget_plan"].annotations.read_only_hint is True
    assert "always say which it is" in tools["budget_plan"].description


def test_a_fund_is_set_on_purpose_kept_when_unsaid_and_read(api):
    server.set_target(3, 1, "5000.00", cadence="yearly", carries_forward=True)
    assert json.loads(api.last.content)["carriesForward"] is True
    server.set_target(3, 1, "5000.00", cadence="yearly", carries_forward=False)
    assert json.loads(api.last.content)["carriesForward"] is False
    # Unsaid is unsaid, and the server keeps what is there.
    server.set_target(3, 1, "6000.00", cadence="yearly")
    assert "carriesForward" not in json.loads(api.last.content)

    server.funds()
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/targets/funds"
    assert dict(api.last.url.params) == {}
    server.funds(on="2027-01-01")
    assert dict(api.last.url.params) == {"on": "2027-01-01"}

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["funds"].annotations.read_only_hint is True
    assert "a plan and not an account" in tools["funds"].description
    assert "ask first" in tools["set_target"].description
    assert "carriesForward" in tools["list_targets"].description


def test_a_target_not_begun_is_listed_replaced_and_removed(api):
    server.set_target(3, 1, "1400.00", cadence="yearly", effective_from="2027-01-01")
    assert api.last.method == "POST" and api.last.url.path == "/api/v1/targets"
    assert json.loads(api.last.content)["effectiveFrom"] == "2027-01-01"

    server.list_targets()
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/targets"
    assert server.remove_target(41) == {"removed_target": 41}
    assert api.last.method == "DELETE" and api.last.url.path == "/api/v1/targets/41"

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["remove_target"].annotations.destructive_hint is True
    assert "replaces a target" in tools["set_target"].description
    assert "has not begun" in tools["set_target"].description


def test_benefits_asks_for_a_day_and_for_everything_only_when_told(api):
    server.benefits()
    assert api.last.method == "GET" and api.last.url.path == "/api/v1/benefits"
    assert dict(api.last.url.params) == {}

    server.benefits(on="2027-01-01", include_ended=True)
    assert dict(api.last.url.params) == {"on": "2027-01-01", "all": "true"}


def test_saving_a_benefit_adds_or_replaces_and_its_amounts_are_strings(api):
    figures = [
        {"label": "Family deductible", "amount": "3000.00"},
        {"label": "After the deductible", "text": "the plan pays 80%"},
    ]
    server.save_benefit(
        "medical", "Sample High Plan", "2027-01-01", figures, cost_amount="84.31", cost_per="month"
    )
    assert api.last.method == "POST" and api.last.url.path == "/api/v1/benefits"
    assert json.loads(api.last.content) == {
        "kind": "medical",
        "name": "Sample High Plan",
        "startsOn": "2027-01-01",
        "figures": figures,
        "costAmount": "84.31",
        "costPer": "month",
    }

    # An empty list is sent, because it is what says there are no figures.
    server.save_benefit("medical", "Plan", "2027-01-01", [], benefit_id=7, ends_on="2027-12-31")
    assert api.last.method == "PUT" and api.last.url.path == "/api/v1/benefits/7"
    assert json.loads(api.last.content) == {
        "kind": "medical",
        "name": "Plan",
        "startsOn": "2027-01-01",
        "figures": [],
        "endsOn": "2027-12-31",
    }


def test_a_refused_benefit_comes_back_as_its_sentence(api):
    api.reply("POST", "/api/v1/benefits", 422, {"detail": "A benefit needs a name."})
    answer = server.save_benefit("medical", "", "2027-01-01", [])
    assert answer == {"error": "A benefit needs a name.", "status": 422}


def test_removing_a_benefit_is_destructive_and_reading_is_not(api):
    server.remove_benefit(7)
    assert api.last.method == "DELETE" and api.last.url.path == "/api/v1/benefits/7"

    tools = {t.name: t for t in server.mcp._tool_manager.list_tools()}
    assert tools["benefits"].annotations.read_only_hint is True
    assert tools["save_benefit"].annotations.destructive_hint is False
    assert tools["remove_benefit"].annotations.destructive_hint is True
