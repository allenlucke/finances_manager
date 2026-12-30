"""The name of an option contract, as every exchange and broker writes one: the root, the day it
expires, C or P, and the strike times 1000 in 8 digits. ``AAPL270115C00350000`` is the AAPL 350 call
that expires on January 15, 2027.
"""

from __future__ import annotations

import re
from dataclasses import dataclass
from datetime import date
from decimal import Decimal

_OCC = re.compile(r"([A-Z0-9]{1,6})(\d{6})([CP])(\d{8})")


@dataclass(frozen=True)
class Contract:
    root: str
    expires_on: date
    kind: str  # call or put
    strike: Decimal


def parse_contract(symbol: str) -> Contract | None:
    """``AAPL261230C00270000`` is the AAPL 270 call that expires on December 30, 2026."""
    match = _OCC.fullmatch(symbol)
    if match is None:
        return None
    root, day, kind, strike = match.groups()
    try:
        expires_on = date(2000 + int(day[:2]), int(day[2:4]), int(day[4:]))
    except ValueError:
        return None
    return Contract(root, expires_on, "call" if kind == "C" else "put", Decimal(int(strike)) / 1000)


def root_of(underlying: str) -> str:
    """A share class loses its dot in a contract's name: BRK.B is BRKB."""
    return underlying.replace(".", "").replace("-", "")


def contract_name(underlying: str, expires_on: date, kind: str, strike: Decimal) -> str | None:
    """The name of the ordinary contract, or None when nothing could be called that."""
    thousandths = strike * 1000
    if thousandths != thousandths.to_integral_value() or not 0 < thousandths < 10**8:
        return None
    letter = "C" if kind == "call" else "P"
    name = f"{root_of(underlying)}{expires_on:%y%m%d}{letter}{int(thousandths):08d}"
    return name if parse_contract(name) else None
