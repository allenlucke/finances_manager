"""The symbols a whole-list study runs on (D-19).

Fixed and written down before any result was seen, so the list cannot be chosen by how a strategy
did on it. Do not add or drop a symbol after looking at a study; that is the mistake this file
exists to prevent. If the list has to change, change the date with it and run everything again.
"""

from __future__ import annotations

from datetime import date

from finances_ai.study_models import StudyUniverse

UNIVERSE = StudyUniverse(
    name="50 heavily traded US stocks and ETFs",
    chosen_on=date(2026, 12, 24),
    how=(
        "Written down on Dec 24, 2026, before either strategy had been run on real prices. "
        "Twelve large ETFs, then 38 large companies that were already public and heavily "
        "traded in January 2016, from several industries. Picked from general knowledge of what "
        "trades most, not ranked from volume figures."
    ),
    caution=(
        "The list was picked in 2026, so it leans toward companies that lasted and grew. That "
        "helps any strategy that only buys, and it helps buy and hold at least as much."
    ),
    symbols=[
        *("SPY", "QQQ", "IWM", "DIA", "EEM", "EFA", "XLF", "XLE", "XLK", "GLD", "TLT", "HYG"),
        *("AAPL", "MSFT", "AMZN", "GOOGL", "META", "NVDA", "TSLA", "AMD", "INTC", "MU"),
        *("CSCO", "ORCL", "NFLX", "QCOM", "BAC", "JPM", "C", "WFC", "GS", "F", "GM", "GE"),
        *("T", "VZ", "XOM", "CVX", "PFE", "MRK", "JNJ", "KO", "WMT", "DIS", "BA", "CMCSA"),
        *("NKE", "SBUX", "HD", "CAT"),
    ],
)
