"""Which finance tools the assistant may use (D-27).

Every tool the MCP server has is named here once, as something that reads, something that writes, or
something withheld. `test_tools.py` reads the server's source and fails when a tool is missing, so a
tool added there cannot reach the assistant until somebody has decided what it is.

The value beside a reading tool is what the person sees while it runs.
"""

from __future__ import annotations

SERVER = "finances"

READ: dict[str, str] = {
    "list_accounts": "Looking at your accounts",
    "net_worth": "Looking at your net worth",
    "list_entities": "Looking at your sets of books",
    "list_categories": "Looking at your categories",
    "list_targets": "Looking at your budget targets",
    "funds": "Looking at the funds that build up",
    "list_transactions": "Looking at your transactions",
    "review_queue": "Looking at what is waiting for a category",
    "spending": "Looking at your spending",
    "reconciliation": "Checking the statements against the ledger",
    "monthly_totals": "Adding up the months",
    "import_history": "Looking at past imports",
    "list_holdings": "Looking at your holdings",
    "list_deleted_transactions": "Looking at deleted transactions",
    "market_status": "Checking whether prices are on",
    "watchlist": "Looking at your watchlist",
    "quotes": "Looking at the latest prices",
    "symbol_detail": "Looking at that symbol",
    "filings": "Looking at what the company filed",
    "options_watch": "Looking at what its options did",
    "holdings_at_market": "Pricing your holdings",
    "portfolio": "Looking at your investments as a whole",
    "performance_beside_index": "Looking at how your investments did beside the index",
    "list_price_alerts": "Looking at your price alerts",
    "alert_events": "Looking at alerts that fired",
    "trading_status": "Checking the trading switch",
    "list_orders": "Looking at your orders",
    "order_events": "Looking at an order's history",
    "strategy_catalog": "Looking at the strategies there are",
    "list_backtests": "Looking at your backtests",
    "tested_so_far": "Looking at what has been tested",
    "backtest_detail": "Reading a backtest",
    "study_universe": "Looking at the lists a study can use",
    "study_progress": "Checking the running study",
    "study_summary": "Reading a study",
    "list_event_sets": "Looking at your event studies",
    "event_study": "Reading an event study",
    "insider_purchases_seen": "Looking at the record of insider filings",
    "list_ideas": "Looking at your notebook",
    "idea": "Reading an idea in the notebook",
    "idea_record": "Looking at how past ideas did",
    "purchases_without_a_reason": "Looking at purchases with no reason written",
    "list_strategies": "Looking at your saved strategies",
    "system_status": "Checking the system",
    "needs_a_look": "Looking at what needs a look",
    "hidden_items": "Looking at what you have hidden",
    "digest_settings": "Looking at your notification settings",
    "recent_briefs": "Looking at your briefs",
    "list_reminders": "Looking at your reminders",
    "recurring_charges": "Looking at your recurring charges",
    "year_in_review": "Looking at the year",
    "net_worth_history": "Looking at your net worth over time",
    "net_worth_worked_history": "Working out your past net worth",
    "quiet_stretches": "Looking at stretches you said were quiet",
    "unmatched_security_names": "Looking at unmatched fund names",
    "categorization_stats": "Looking at how categorizing has gone",
    "paid_for_business": "Looking at what the household paid for the business",
    "propose_budget": "Working out what a budget could look like",
    "budget_plan": "Checking whether the budget adds up",
    "what_to_fetch_next": "Checking which accounts need new files",
    "money_over_time": "Looking at money over time",
    "giving": "Looking at your tithing",
    "benefits": "Looking at your benefits",
}

WRITE: frozenset[str] = frozenset(
    {
        "add_events",
        "add_idea",
        "add_reminder",
        "cancel_order",
        "categorize_transaction",
        "complete_reminder",
        "snooze_reminder",
        "confirm_order",
        "confirm_quiet",
        "correct_transaction",
        "create_account",
        "create_category",
        "create_entity",
        "delete_backtest",
        "delete_checkpoint",
        "delete_price_alert",
        "delete_reminder",
        "delete_strategy",
        "delete_study",
        "delete_transaction",
        "end_recurring",
        "evaluate_strategies",
        "forget_net_worth_day",
        "hide_item",
        "import_positions",
        "import_statement",
        "mark_order_placed",
        "match_security_name",
        "mute_recurring",
        "pause_price_alert",
        "propose_option_order",
        "propose_order",
        "record_transaction",
        "refresh_quotes",
        "remove_benefit",
        "remove_giving_plan",
        "remove_security_name_match",
        "remove_target",
        "rename_category",
        "rename_entity",
        "reply_to_idea",
        "restore_transaction",
        "run_backtest",
        "run_event_study",
        "save_benefit",
        "save_strategy",
        "send_digest",
        "set_balance",
        "set_books",
        "set_category_parent",
        "set_digest_settings",
        "set_giving_plan",
        "set_note",
        "set_price_alert",
        "set_secured_by",
        "set_strategy_active",
        "set_target",
        "set_transfer",
        "snapshot_net_worth",
        "split_transaction",
        "start_study",
        "stop_study",
        "suggest_categories",
        "sync_orders",
        "undo_quiet",
        "unhide_item",
        "unwatch_symbol",
        "update_account",
        "watch_symbol",
    }
)

# Reads, and still not given. One lists files in folders on this Mac, which is not the ledger.
# The other two are for writing an option order, and no order tool is ever given.
WITHHELD: frozenset[str] = frozenset({"find_statement_files", "open_options", "option_contracts"})


def qualified(name: str) -> str:
    """The name Claude Code knows an MCP tool by."""
    return f"mcp__{SERVER}__{name}"


def allowed() -> list[str]:
    return [qualified(name) for name in sorted(READ)]


def denied() -> list[str]:
    return [qualified(name) for name in sorted(WRITE | WITHHELD)]


def short_name(tool: str) -> str | None:
    """The plain name of one of the allowed tools, or None for anything else."""
    prefix = qualified("")
    name = tool.removeprefix(prefix) if tool.startswith(prefix) else ""
    return name if name in READ else None
