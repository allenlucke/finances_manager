"""New Form 4 filings, as soon as the SEC lists them (M13l).

Two addresses, asked through ``SecFilings`` so that the contact, the pace and the hour after a
refusal are shared with everything else that asks the SEC:

  the newest       GET https://www.sec.gov/cgi-bin/browse-edgar?action=getcurrent&type=4&owner=only
                       &count=100&output=atom
  one filing       GET https://www.sec.gov/Archives/edgar/data/<cik>/<number>/<number>.txt

The second is the whole filing as it was sent, with the second it was accepted at the top and the
form's own XML inside, so one request has both.

Written from what others have published about the list, not from a live answer. It relies on this:

  a filing has a row for the company, marked (Issuer), and one for each person, marked (Reporting)
  ``updated`` is when the SEC accepted it, with New York's offset
  ``type=4`` matches anything that begins with a 4, so the form is read from ``category``
  100 rows is the most one answer has

This reads and says what is there. Whether a filing is a purchase worth keeping is for the API
(``InsiderPurchaseRules``).
"""

from __future__ import annotations

import re
import xml.etree.ElementTree as ET
from datetime import datetime
from decimal import Decimal, InvalidOperation
from email.utils import parsedate_to_datetime

from finances_ai.insider_models import (
    InsiderFiling,
    ListedFiling,
    ListedFilings,
    Owner,
    Trade,
)
from finances_ai.market.filings import SEC_FILES_URL, SecFilings, SecRefused
from finances_ai.market.provider import NEW_YORK, MarketDataError

MOST_ROWS = 100
LIST = (
    "/cgi-bin/browse-edgar?action=getcurrent&type=4&company=&dateb=&owner=only"
    f"&start=0&count={MOST_ROWS}&output=atom"
)
_ATOM = "{http://www.w3.org/2005/Atom}"
_NUMBER = re.compile(r"accession-number=(\d{10}-\d{2}-\d{6})$")
_KEPT_UNDER = re.compile(r"/Archives/edgar/data/(\d{1,10})/")
_ISSUER = re.compile(r"\((\d{1,10})\)\s*\(Issuer\)\s*$", re.IGNORECASE)
_ACCEPTED = re.compile(rb"<ACCEPTANCE-DATETIME>\s*(\d{14})")
_END = b"</ownershipDocument>"
_FORM = re.compile(rb"<ownershipDocument[\s>].*?</ownershipDocument>", re.DOTALL)
_DECLARES = re.compile(r"<!\s*(DOCTYPE|ENTITY)", re.IGNORECASE)


class _Unreadable(ValueError):
    """It came, and it is not what it should be."""


def _parsed(raw: bytes) -> ET.Element:
    """XML from outside. Nothing the SEC sends declares an entity, so one that does is refused
    before the parser sees it. It is decoded here, so an encoding cannot hide one."""
    try:
        text = raw.decode("utf-8")
    except UnicodeDecodeError:
        text = raw.decode("iso-8859-1")
    if "\x00" in text or _DECLARES.search(text):
        raise _Unreadable("it declares something of its own")
    try:
        return ET.fromstring(text)
    except (ET.ParseError, ValueError) as exc:
        raise _Unreadable("it is not XML") from exc


def newest(reader: SecFilings, base_url: str = SEC_FILES_URL) -> ListedFilings:
    """The Form 4 filings on the list now, each once."""
    try:
        response, body = reader.fetch(base_url + LIST)
    except SecRefused as exc:
        return ListedFilings(outcome="could_not_ask", detail=str(exc), quiet_seconds=exc.seconds)
    except MarketDataError as exc:
        return ListedFilings(outcome="could_not_ask", detail=str(exc))
    try:
        feed = _parsed(body)
        if feed.tag != f"{_ATOM}feed":
            raise _Unreadable("it is not a feed")
    except _Unreadable:
        # It may be a page saying the site is down, so it is asked again like any other trouble.
        return ListedFilings(
            outcome="could_not_ask", detail="The SEC's list of new filings could not be read"
        )
    rows = feed.findall(f"{_ATOM}entry")
    found: dict[str, ListedFiling] = {}
    unreadable = 0
    for row in rows:
        try:
            listed = _listed(row)
        except _Unreadable:
            unreadable += 1
            continue
        if listed is None:
            continue
        before = found.setdefault(listed.accession_number, listed)
        before.issuer_cik = before.issuer_cik or listed.issuer_cik
    return ListedFilings(
        outcome="found",
        filings=list(found.values()),
        full=len(rows) >= MOST_ROWS,
        unreadable=unreadable,
        answered_at=_http_date(response.headers.get("Date")),
    )


def _listed(row: ET.Element) -> ListedFiling | None:
    """One row, or None for another kind of form."""
    category = row.find(f"{_ATOM}category")
    form = (category.get("term") or "").strip() if category is not None else ""
    if not form:
        raise _Unreadable("no form")
    if form not in ("4", "4/A"):
        return None
    number = _NUMBER.search((row.findtext(f"{_ATOM}id") or "").strip())
    link = row.find(f"{_ATOM}link")
    kept = _KEPT_UNDER.search(link.get("href") or "") if link is not None else None
    if number is None or kept is None:
        raise _Unreadable("no number")
    issuer = _ISSUER.search((row.findtext(f"{_ATOM}title") or "").strip())
    return ListedFiling(
        accession_number=number[1],
        form=form,
        cik=int(kept[1]),
        issuer_cik=int(issuer[1]) if issuer else None,
        accepted_at=_moment(row.findtext(f"{_ATOM}updated")),
    )


def read_filing(
    reader: SecFilings, cik: int, accession: str, base_url: str = SEC_FILES_URL
) -> InsiderFiling:
    """What one filing says, by its own XML."""
    url = f"{base_url}/Archives/edgar/data/{cik}/{accession.replace('-', '')}/{accession}.txt"
    try:
        _, body = reader.fetch(url, until=_END)
    except SecRefused as exc:
        return InsiderFiling(
            accession_number=accession,
            outcome="could_not_ask",
            detail=str(exc),
            quiet_seconds=exc.seconds,
        )
    except MarketDataError as exc:
        return InsiderFiling(accession_number=accession, outcome="could_not_ask", detail=str(exc))
    accepted = _ACCEPTED.search(body)
    accepted_at = _new_york(accepted[1].decode()) if accepted else None
    try:
        form = _FORM.search(body)
        if form is None:
            raise _Unreadable("no form in it")
        return _filing(accession, _parsed(form[0]), accepted_at)
    except _Unreadable:
        return InsiderFiling(
            accession_number=accession,
            outcome="unreadable",
            detail="The filing could not be read",
            accepted_at=accepted_at,
        )


def _filing(accession: str, form: ET.Element, accepted_at: datetime | None) -> InsiderFiling:
    cik = _text(form, "issuer/issuerCik")
    return InsiderFiling(
        accession_number=accession,
        outcome="found",
        form=_text(form, "documentType"),
        accepted_at=accepted_at,
        issuer_cik=int(cik) if cik and re.fullmatch(r"\d{1,10}", cik) else None,
        issuer_name=_text(form, "issuer/issuerName"),
        symbol=_text(form, "issuer/issuerTradingSymbol"),
        owners=[
            Owner(
                officer=_flag(owner, "isOfficer"),
                director=_flag(owner, "isDirector"),
                ten_percent=_flag(owner, "isTenPercentOwner"),
            )
            for owner in form.findall("reportingOwner")
        ],
        trades=[_trade(t) for t in form.findall("nonDerivativeTable/nonDerivativeTransaction")],
    )


def _trade(row: ET.Element) -> Trade:
    way = _text(row, "transactionAmounts/transactionAcquiredDisposedCode/value")
    return Trade(
        code=_text(row, "transactionCoding/transactionCode"),
        acquired={"A": True, "D": False}.get(way or ""),
        shares=_number(_text(row, "transactionAmounts/transactionShares/value")),
        price=_number(_text(row, "transactionAmounts/transactionPricePerShare/value")),
    )


def _text(at: ET.Element, path: str) -> str | None:
    return (at.findtext(path) or "").strip() or None


def _flag(owner: ET.Element, name: str) -> bool:
    """Written as 1 or as true. One that is not there is a no."""
    said = _text(owner, f"reportingOwnerRelationship/{name}")
    return (said or "").lower() in ("1", "true")


def _number(text: str | None) -> Decimal | None:
    try:
        value = Decimal(text) if text else None
    except InvalidOperation:
        return None
    return value if value is not None and value.is_finite() and value >= 0 else None


def _moment(text: str | None) -> datetime | None:
    try:
        at = datetime.fromisoformat((text or "").strip())
    except ValueError:
        return None
    return at if at.tzinfo else None


def _new_york(digits: str) -> datetime | None:
    """The filing's own header has New York's clock and no zone."""
    try:
        return datetime.strptime(digits, "%Y%m%d%H%M%S").replace(tzinfo=NEW_YORK)
    except ValueError:
        return None


def _http_date(text: str | None) -> datetime | None:
    try:
        return parsedate_to_datetime(text) if text else None
    except ValueError:
        return None


__all__ = ["newest", "read_filing"]
