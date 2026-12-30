"""Every finance tool is named in tools.py, as what the MCP server itself says it is."""

import ast

from finances_assistant import tools
from finances_assistant.claude import REPOSITORY

SERVER = REPOSITORY / "services/mcp/src/finances_mcp/server.py"


def server_tools() -> dict[str, str]:
    """Each tool in the MCP server's source, and the annotation it carries.

    Read from the source rather than imported: the two packages have separate environments.
    """
    found = {}
    for node in ast.parse(SERVER.read_text()).body:
        if not isinstance(node, ast.FunctionDef):
            continue
        for decorator in node.decorator_list:
            if isinstance(decorator, ast.Call) and ast.unparse(decorator.func) == "mcp.tool":
                marks = {k.arg: ast.unparse(k.value) for k in decorator.keywords}
                found[node.name] = marks.get("annotations", "none")
    return found


def test_every_tool_is_classified_once():
    named = [*tools.READ, *tools.WRITE, *tools.WITHHELD]

    assert len(server_tools()) > 80
    assert sorted(named) == sorted(server_tools())


def test_a_tool_that_reads_is_one_the_server_marks_read_only():
    marks = server_tools()

    assert {marks[name] for name in tools.READ} == {"READS"}
    assert {marks[name] for name in tools.WRITE} == {"WRITES", "REMOVES"}


def test_no_order_can_be_made_or_changed():
    for name in (
        "propose_order",
        "propose_option_order",
        "option_contracts",
        "open_options",
        "confirm_order",
        "cancel_order",
        "mark_order_placed",
    ):
        assert tools.qualified(name) in tools.denied()
        assert tools.qualified(name) not in tools.allowed()


def test_nothing_is_both_allowed_and_denied():
    assert not set(tools.allowed()) & set(tools.denied())
