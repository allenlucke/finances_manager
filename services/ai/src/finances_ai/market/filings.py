"""What a company has filed with the SEC (M13c).

Three addresses, all free and none needing a key:

  ticker to CIK   GET https://www.sec.gov/files/company_tickers.json
  a company's     GET https://data.sec.gov/submissions/CIK##########.json
  its older ones  GET https://data.sec.gov/submissions/<a name that answer lists, with its days>

The SEC asks an automated reader to name a contact in its User-Agent, so with no contact set nothing
is asked at all. What leaves is that contact and a company's number, never who holds it or how much.

At most five requests a second, half of what the SEC allows. A 429 or a 403 is the SEC asking for
fewer, so nothing more is sent for an hour. The list of tickers is kept in memory for a day.

A Form 4 is an insider's filing, and the list does not say whether shares were bought or sold. Nor
does it say whether a large holder's filing is about this company or by it about another.
"""

from __future__ import annotations

import json
import math
import re
from collections.abc import Callable, Iterator
from datetime import date, datetime, timedelta
from threading import Lock
from time import monotonic, sleep

import httpx

from finances_ai.market.provider import MarketDataError
from finances_ai.symbol_models import Filing, FilingKind, SymbolFilings

SEC_FILES_URL = "https://www.sec.gov"
SEC_DATA_URL = "https://data.sec.gov"
ARCHIVES = "https://www.sec.gov/Archives/edgar/data"
CLIENT_NAME = "filings-reader"
OFF = (
    "Company filings are off. Set SEC_CONTACT_EMAIL to an address the SEC can write to: it asks "
    "every automated reader to name one."
)

_SECONDS_BETWEEN = 0.2
_KEEP_TICKERS = 24 * 60 * 60.0
_AFTER_REFUSAL = 60 * 60.0
# The list of every company's ticker is under 1 MB. The longest lists of filings are a few.
_MOST_BYTES = 30_000_000
# One answer reads this many lists of older filings at most, and starts no more after this long: the
# API waits 30 seconds, and a large bank has dozens of lists.
_OLDER_AT_ONCE = 6
_SECONDS_FOR_OLDER = 15.0

# Plain ASCII with no space: it goes into a header.
_CONTACT = re.compile(r"[!-?A-~]+@[!-?A-~]+\.[!-?A-~]+")
_ACCESSION = re.compile(r"\d{10}-\d{2}-\d{6}")
_OLDER = re.compile(r"CIK\d{10}-submissions-\d{3,}\.json")
_DOCUMENT = re.compile(r"[A-Za-z0-9_\-][A-Za-z0-9._\-]*(/[A-Za-z0-9_\-][A-Za-z0-9._\-]*)*")

# The SEC's titles for the items of Form 8-K. The longest are cut to what they are about.
ITEMS = {
    "1.01": "entry into a material definitive agreement",
    "1.02": "termination of a material definitive agreement",
    "1.03": "bankruptcy or receivership",
    "2.01": "completion of acquisition or disposition of assets",
    "2.02": "results",
    "2.05": "costs associated with exit or disposal activities",
    "2.06": "material impairments",
    "4.01": "changes in the company's certifying accountant",
    "4.02": "non-reliance on previously issued financial statements",
    "5.02": "departure, election or appointment of directors or officers",
    "5.07": "submission of matters to a vote of security holders",
    "7.01": "Regulation FD disclosure",
    "8.01": "other events",
}
# Says only that something is attached, so it is left out when another item says what.
_EXHIBITS = "9.01"


class FilingsOff(RuntimeError):
    """No contact is set, so nothing is asked. Its words name the setting."""


class SecRefused(MarketDataError):
    """The SEC asked for fewer requests, now or within the hour. ``seconds`` is how long is left."""

    def __init__(self, words: str, seconds: int) -> None:
        super().__init__(words)
        self.seconds = seconds


class SecFilings:
    """One per process: the pace, the hour after a refusal and the tickers are kept in it."""

    name = "sec"

    def __init__(
        self,
        contact: str,
        files_url: str = SEC_FILES_URL,
        data_url: str = SEC_DATA_URL,
        clock: Callable[[], float] = monotonic,
        pause: Callable[[float], None] = sleep,
    ) -> None:
        self._files_url = files_url
        self._data_url = data_url
        self._clock = clock
        self._pause = pause
        self._client = httpx.Client(
            headers={"User-Agent": f"{CLIENT_NAME} {contact}"}, timeout=10.0
        )
        self._lock = Lock()
        self._turns = Lock()
        self._next_at = clock()
        self._refused_until: float | None = None
        self._ciks: dict[str, int] = {}
        self._ciks_until: float | None = None

    def filings(self, symbol: str, since: date) -> SymbolFilings:
        """What was filed on or after ``since``, newest first."""

        def answer(outcome: str, **more: object) -> SymbolFilings:
            return SymbolFilings(
                symbol=symbol, outcome=outcome, source=self.name, since=since, **more
            )

        try:
            # One at a time: the list of tickers is read once for all of them.
            with self._lock:
                # A class of share has a dot here and a dash there.
                cik = self._tickers().get(symbol.upper().replace(".", "-"))
                if cik is None:
                    return answer("not_carried")
                body = self._read(f"{self._data_url}/submissions/CIK{cik:010d}.json")
            found = [f for f in _filings(body, cik) if f.filed_on >= since]
        except MarketDataError as exc:
            return answer("could_not_ask", detail=str(exc))
        found.sort(key=lambda f: (f.filed_on, f.accession_number), reverse=True)
        return answer("found" if found else "nothing_in_range", cik=cik, filings=found)

    def results(self, symbol: str, since: date, until: date) -> SymbolFilings:
        """The days it reported results: every 8-K with item 2.02 filed in these days, newest first.

        The lists of older filings are read from the newest back, a few in one answer. ``since`` in
        the answer is the first day all of which was read, so one later than was asked for means
        there is more: ask again with ``until`` the day before it.
        """

        def answer(outcome: str, reached: date, **more: object) -> SymbolFilings:
            return SymbolFilings(
                symbol=symbol, outcome=outcome, source=self.name, since=reached, **more
            )

        try:
            with self._lock:
                began = self._clock()
                cik = self._tickers().get(symbol.upper().replace(".", "-"))
                if cik is None:
                    return answer("not_carried", since)
                body = self._read(f"{self._data_url}/submissions/CIK{cik:010d}.json")
                rows = list(_results(_recent(body)))
                older = [f for f in _older(body) if f[1] <= until and f[2] >= since]
                read = 0
                while read < len(older) and read < _OLDER_AT_ONCE:
                    if read and self._clock() - began >= _SECONDS_FOR_OLDER:
                        break
                    page = self._read(f"{self._data_url}/submissions/{older[read][0]}")
                    rows += _results(page)
                    read += 1
            # A day can be on two lists, so only the days after the next list's last are all read.
            reached = since if read == len(older) else older[read][2] + timedelta(days=1)
            # One filing can be on two lists as well.
            by_number = {row[0]: _filing_of(cik, row) for row in rows}
        except MarketDataError as exc:
            return answer("could_not_ask", since, detail=str(exc))
        found = [f for f in by_number.values() if reached <= f.filed_on <= until]
        found.sort(key=lambda f: (f.filed_on, f.accession_number), reverse=True)
        return answer("found" if found else "nothing_in_range", reached, cik=cik, filings=found)

    def _tickers(self) -> dict[str, int]:
        if self._ciks_until is None or self._clock() >= self._ciks_until:
            body = self._read(f"{self._files_url}/files/company_tickers.json")
            try:
                ciks = {str(row["ticker"]).upper(): int(row["cik_str"]) for row in body.values()}
            except (KeyError, TypeError, ValueError) as exc:
                raise MarketDataError("The SEC's list of companies could not be read") from exc
            if not ciks:
                # Taken as an answer, it would say of every company that the SEC does not have it.
                raise MarketDataError("The SEC's list of companies came back empty")
            self._ciks = ciks
            self._ciks_until = self._clock() + _KEEP_TICKERS
        return self._ciks

    def _read(self, url: str) -> dict:
        response, text = self.fetch(url)
        try:
            body = json.loads(text)
        except ValueError:
            body = None
        if not isinstance(body, dict):
            raise MarketDataError("The SEC answered something that could not be read")
        return body

    def fetch(self, url: str, until: bytes | None = None) -> tuple[httpx.Response, bytes]:
        """One answer of the SEC's, at the pace every reader of this process shares. With ``until``,
        nothing is read past the first part that has it.

        A turn is taken and the lock let go before anything is sent, so the watch of new filings
        (``insider``) is not held up by a long read of older ones.
        """
        with self._turns:
            self._not_refused()
            turn = max(self._clock(), self._next_at)
            self._next_at = turn + _SECONDS_BETWEEN
        wait = turn - self._clock()
        if wait > 0:
            self._pause(wait)
            # Another reader may have been refused meanwhile.
            self._not_refused()
        body = bytearray()
        try:
            with self._client.stream("GET", url) as response:
                if response.status_code == 200:
                    for part in response.iter_bytes():
                        body += part
                        if until and until in body[-len(part) - len(until) :]:
                            break
                        if len(body) > _MOST_BYTES:
                            raise MarketDataError("The SEC's answer was too long to read")
        except httpx.HTTPError as exc:
            raise MarketDataError(f"The SEC could not be reached ({type(exc).__name__})") from exc
        if response.status_code in (403, 429):
            self._refused_until = self._clock() + _AFTER_REFUSAL
            raise SecRefused(
                f"The SEC refused the request ({response.status_code})", int(_AFTER_REFUSAL)
            )
        if response.status_code != 200:
            raise MarketDataError(f"The SEC answered {response.status_code}")
        return response, bytes(body)

    def _not_refused(self) -> None:
        left = (self._refused_until or 0) - self._clock()
        if self._refused_until is not None and left > 0:
            raise SecRefused(
                "The SEC asked for fewer requests within the last hour", math.ceil(left)
            )


_UNREADABLE = "The SEC's list of filings could not be read"
Row = tuple[str, str, str, str, str, str]


def _recent(body: dict) -> dict:
    try:
        return body["filings"]["recent"]
    except (KeyError, TypeError) as exc:
        raise MarketDataError(_UNREADABLE) from exc


def _rows(block: dict) -> list[Row]:
    """A list is parallel arrays, one entry a filing in each."""
    try:
        return list(
            zip(
                block["accessionNumber"],
                block["filingDate"],
                block["acceptanceDateTime"],
                block["form"],
                block["items"],
                block["primaryDocument"],
                strict=True,
            )
        )
    except (KeyError, TypeError, ValueError) as exc:
        raise MarketDataError(_UNREADABLE) from exc


def _filings(body: dict, cik: int) -> list[Filing]:
    return [_filing_of(cik, row) for row in _rows(_recent(body))]


def _results(block: dict) -> Iterator[Row]:
    """An amended one is about results already out, so only the first filing is here."""
    for row in _rows(block):
        if row[3] == "8-K" and "2.02" in _numbers(row[4]):
            yield row


def _older(body: dict) -> list[tuple[str, date, date]]:
    """The lists of older filings, each with its first and last day, the newest first."""
    try:
        older = [
            (f["name"], date.fromisoformat(f["filingFrom"]), date.fromisoformat(f["filingTo"]))
            for f in body["filings"]["files"]
        ]
        # The name goes into an address, so it has to be the shape of one.
        if not all(_OLDER.fullmatch(name) for name, _, _ in older):
            raise ValueError("name")
    except (KeyError, TypeError, ValueError) as exc:
        raise MarketDataError(_UNREADABLE) from exc
    return sorted(older, key=lambda f: (f[2], f[1]), reverse=True)


def _filing_of(cik: int, row: Row) -> Filing:
    try:
        return _filing(cik, *row)
    except (AttributeError, TypeError, ValueError) as exc:
        raise MarketDataError(_UNREADABLE) from exc


def _numbers(items: str | None) -> list[str]:
    return [item.strip() for item in (items or "").split(",") if item.strip()]


def _filing(
    cik: int, accession: str, filed: str, accepted: str, form: str, items: str, document: str
) -> Filing:
    if not _ACCESSION.fullmatch(accession) or not form.strip():
        raise ValueError(accession)
    # A name this does not know the shape of gets no link rather than a wrong one.
    document = document if document and _DOCUMENT.fullmatch(document) else None
    numbers = _numbers(items)
    kind, words = _what(form.strip(), numbers)
    return Filing(
        accession_number=accession,
        form=form.strip(),
        filed_on=date.fromisoformat(filed),
        accepted_at=datetime.fromisoformat(accepted.replace("Z", "+00:00")) if accepted else None,
        items=numbers,
        kind=kind,
        words=words,
        primary_document=document,
        url=f"{ARCHIVES}/{cik}/{accession.replace('-', '')}/{document}" if document else None,
    )


def _what(form: str, items: list[str]) -> tuple[FilingKind, list[str]]:
    """What a filing is, in words. An amendment is what it amends, and its form name says so."""
    base = form.removesuffix("/A")
    if base == "8-K":
        said = [i for i in items if i != _EXHIBITS] or items
        words = [ITEMS.get(i, f"8-K item {i}") for i in said]
        if "2.02" in items:
            # Results are what it is known for, whatever else is in it.
            words.sort(key=lambda w: w != ITEMS["2.02"])
            return "results", words
        return "event", words
    if base == "10-Q":
        return "quarterly_report", ["quarterly report"]
    if base == "10-K":
        return "annual_report", ["annual report"]
    if base == "4":
        return "insider", ["insider filing"]
    # The SEC writes both names for the same two forms.
    if base in ("SC 13D", "SC 13G", "SCHEDULE 13D", "SCHEDULE 13G"):
        return "large_holder", ["large holder"]
    return "other", []


_readers: dict[str, SecFilings] = {}
_making = Lock()


def filings_off(environ: dict[str, str]) -> str | None:
    """Why nothing can be asked, or None when it can."""
    contact = environ.get("SEC_CONTACT_EMAIL", "").strip()
    if not contact:
        return OFF
    if not _CONTACT.fullmatch(contact):
        return "Company filings are off. SEC_CONTACT_EMAIL is not an email address."
    return None


def filings_from_env(environ: dict[str, str]) -> SecFilings:
    off = filings_off(environ)
    if off:
        raise FilingsOff(off)
    contact = environ["SEC_CONTACT_EMAIL"].strip()
    with _making:
        if contact not in _readers:
            _readers[contact] = SecFilings(contact)
        return _readers[contact]


__all__ = ["FilingsOff", "SecFilings", "SecRefused", "filings_from_env", "filings_off"]
