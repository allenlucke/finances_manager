"""The named lists of symbols a whole-list study runs on (D-19).

Each is fixed and dated here, so a list cannot be chosen by how a strategy did on it. Do not add or
drop a symbol after looking at a study; that is the mistake this file exists to prevent. If a list
has to change, give it another key and leave the old one, because kept results name it.

**traded_2026**, the default, is what trades most today. That is hindsight: it already has the names
that became huge.

**funds_2016** was made to have as little hindsight as possible. The rule, which reads nothing after
2015:

1. The nine original Select Sector SPDR funds, which divided the S&P 500 among them.
2. One heavily traded fund for each broad market a US investor could buy: large US companies, the
   Nasdaq 100, small US companies, the Dow, developed markets abroad, emerging markets, long
   Treasuries, 7 to 10 year Treasuries, investment grade corporate bonds, high yield corporate
   bonds, gold, and US real estate.
3. Each had to have traded for years before the study begins on January 4, 2016. The youngest began
   in 2007.

XLRE and XLC, the other two sector funds, are left out by the third part: XLRE began in October 2015
and XLC in 2018. "Heavily traded" is general knowledge about 2015 and not a ranking of volume.
"""

from __future__ import annotations

from datetime import date

from finances_ai.market.backtest import BacktestError
from finances_ai.study_models import StudyUniverse

UNIVERSE = StudyUniverse(
    key="traded_2026",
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

# The year each fund began trading.
FUNDS_2016_BEGAN = {
    "XLB": 1998,
    "XLE": 1998,
    "XLF": 1998,
    "XLI": 1998,
    "XLK": 1998,
    "XLP": 1998,
    "XLU": 1998,
    "XLV": 1998,
    "XLY": 1998,
    "SPY": 1993,
    "QQQ": 1999,
    "IWM": 2000,
    "DIA": 1998,
    "EFA": 2001,
    "EEM": 2003,
    "TLT": 2002,
    "IEF": 2002,
    "LQD": 2002,
    "HYG": 2007,
    "GLD": 2004,
    "VNQ": 2004,
}

FUNDS_2016 = StudyUniverse(
    key="funds_2016",
    name="21 broad funds that were trading long before 2016",
    chosen_on=date(2026, 12, 25),
    how=(
        "Written down on Dec 25, 2026, before anything had been run on it. Chosen by a rule and "
        "not by how they did: the nine original US sector funds, and one heavily traded fund for "
        "each broad market, all of them begun by 2007. The sector funds XLRE and XLC are left out "
        "because they began in October 2015 and in 2018."
    ),
    caution=(
        "This list was fixed by a rule about 2015: broad funds that had already traded for years. "
        "So hindsight is small, but it is not zero, because the rule was written in 2026 and funds "
        "that have closed since are missing. These are funds and not single stocks, so the big "
        "winners are diluted inside them."
    ),
    symbols=list(FUNDS_2016_BEGAN),
    by_rule=True,
    holds="funds",
)

# The first is the default.
UNIVERSES = [UNIVERSE, FUNDS_2016]


def universe_called(key: str | None) -> StudyUniverse:
    """A list by its key, or the default when none is named."""
    if key is None:
        return UNIVERSE
    for universe in UNIVERSES:
        if universe.key == key:
            return universe
    raise BacktestError(
        f"There is no list called {key!r}. The lists are {', '.join(u.key for u in UNIVERSES)}."
    )
