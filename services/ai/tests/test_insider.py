"""The SEC's list of new Form 4 filings, and one filing read (M13l).

Every sample here was written by hand from what others have published about the list, with made-up
companies and numbers. The SEC is never asked: a server on this machine stands in for it.
"""

import threading
from datetime import UTC, date, datetime
from decimal import Decimal
from http.server import BaseHTTPRequestHandler, HTTPServer

import httpx
import pytest
from fastapi.testclient import TestClient

from finances_ai.app import app
from finances_ai.market import filings as module
from finances_ai.market.filings import SecFilings
from finances_ai.market.insider import LIST, newest, read_filing
from finances_ai.market.provider import AlpacaProvider, FakeProvider, MarketDataError

CONTACT = "reader@example.invalid"
ONE, TWO, THREE = "0009900001-26-000001", "0009900001-26-000002", "0009900001-26-000003"


def row(title, number, form="4", cik=9900001, updated="2026-06-02T10:15:07-04:00"):
    return f"""<entry>
<title>{title}</title>
<link rel="alternate" type="text/html" href="https://www.sec.gov/Archives/edgar/data/{cik}/{number.replace("-", "")}/{number}-index.htm"/>
<summary type="html">
 &lt;b&gt;Filed:&lt;/b&gt; 2026-06-02 &lt;b&gt;AccNo:&lt;/b&gt; {number} &lt;b&gt;Size:&lt;/b&gt; 5 KB
</summary>
<updated>{updated}</updated>
<category scheme="https://www.sec.gov/" label="form type" term="{form}"/>
<id>urn:tag:sec.gov,2008:accession-number={number}</id>
</entry>"""


def feed(*rows, encoding="ISO-8859-1"):
    return f"""<?xml version="1.0" encoding="{encoding}" ?>
<feed xmlns="http://www.w3.org/2005/Atom">
<title>Latest Filings - Tue, 02 Jun 2026 10:15:30 EDT</title>
<updated>2026-06-02T10:15:30-04:00</updated>
{"".join(rows)}
</feed>""".encode(encoding)


SAMPLE = feed(
    row("4 - Person One (0009900077) (Reporting)", ONE, cik=9900077),
    row("4 - Example Caf\xe9 Corp (0009900001) (Issuer)", ONE),
    row("4/A - Example Two Inc (0009900002) (Issuer)", TWO, form="4/A", cik=9900002),
    row("424B2 - Example Bank (0009900003) (Filer)", THREE, form="424B2"),
)


def owner(officer="0", director="1", ten="0"):
    return f"""<reportingOwner>
  <reportingOwnerId><rptOwnerCik>0009900077</rptOwnerCik><rptOwnerName>Person One</rptOwnerName></reportingOwnerId>
  <reportingOwnerRelationship><isDirector>{director}</isDirector><isOfficer>{officer}</isOfficer>
  <isTenPercentOwner>{ten}</isTenPercentOwner></reportingOwnerRelationship>
</reportingOwner>"""


def trade(shares="10000", price="<value>30.50</value>", code="P", way="A"):
    return f"""<nonDerivativeTransaction>
  <securityTitle><value>Common Stock</value></securityTitle>
  <transactionCoding><transactionFormType>4</transactionFormType><transactionCode>{code}</transactionCode></transactionCoding>
  <transactionAmounts>
    <transactionShares><value>{shares}</value></transactionShares>
    <transactionPricePerShare>{price}<footnoteId id="F1"/></transactionPricePerShare>
    <transactionAcquiredDisposedCode><value>{way}</value></transactionAcquiredDisposedCode>
  </transactionAmounts>
</nonDerivativeTransaction>"""


def submission(*, form="4", owners=None, trades=None, before="", symbol="ZZEX"):
    return f"""<SEC-DOCUMENT>{ONE}.txt : 20260602
<SEC-HEADER>{ONE}.hdr.sgml : 20260602
<ACCEPTANCE-DATETIME>20260602101507
ACCESSION NUMBER:		{ONE}
</SEC-HEADER>
<DOCUMENT>
<TYPE>4
<TEXT>
<XML>
<?xml version="1.0"?>
<ownershipDocument>{before}
<schemaVersion>X0508</schemaVersion>
<documentType>{form}</documentType>
<issuer><issuerCik>0009900001</issuerCik><issuerName>Example &amp; Sons Corp</issuerName><issuerTradingSymbol>{symbol}</issuerTradingSymbol></issuer>
{owner() if owners is None else owners}
<nonDerivativeTable>{trade() if trades is None else trades}</nonDerivativeTable>
<derivativeTable><derivativeTransaction><transactionCoding><transactionCode>P</transactionCode></transactionCoding></derivativeTransaction></derivativeTable>
</ownershipDocument>
</XML>
</TEXT>
</DOCUMENT>
</SEC-DOCUMENT>""".encode()


DOCUMENT = f"/Archives/edgar/data/9900001/{ONE.replace('-', '')}/{ONE}.txt"


class Sec(BaseHTTPRequestHandler):
    answers: dict = {}
    seen: list = []

    def do_GET(self):
        self.seen.append((self.path, dict(self.headers)))
        status, body = self.answers.get(self.path, (404, b"not here"))
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        pass


class Local:
    def __init__(self):
        self.handler = type(
            "H",
            (Sec,),
            {"seen": [], "answers": {LIST: (200, SAMPLE), DOCUMENT: (200, submission())}},
        )
        self.server = HTTPServer(("127.0.0.1", 0), self.handler)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.url = f"http://127.0.0.1:{self.server.server_port}"
        self.now = 1000.0
        self.waits = []
        self.reader = SecFilings(CONTACT, self.url, self.url, lambda: self.now, self._pause)

    def _pause(self, seconds):
        self.waits.append(seconds)
        self.now += seconds

    def newest(self):
        return newest(self.reader, self.url)

    def read(self):
        return read_filing(self.reader, 9900001, ONE, self.url)

    def answer(self, path, status, body):
        self.handler.answers[path] = (status, body)


@pytest.fixture
def sec():
    local = Local()
    yield local
    local.server.shutdown()
    local.server.server_close()


def test_the_list_has_each_form_4_once_with_the_secs_time_and_the_company(sec):
    found = sec.newest()

    assert (found.outcome, found.full, found.unreadable) == ("found", False, 0)
    assert [(f.accession_number, f.form) for f in found.filings] == [(ONE, "4"), (TWO, "4/A")]
    first = found.filings[0]
    assert (first.cik, first.issuer_cik) == (9900077, 9900001)
    assert first.accepted_at == datetime(2026, 6, 2, 14, 15, 7, tzinfo=UTC)
    assert found.answered_at is not None and found.answered_at.tzinfo is not None
    assert [path for path, _ in sec.handler.seen] == [LIST]
    assert sec.handler.seen[0][1]["User-Agent"] == f"filings-reader {CONTACT}"


def test_a_row_that_cannot_be_read_is_counted_and_a_full_list_says_so(sec):
    good = row("4 - Example Corp (0009900001) (Issuer)", ONE)
    sec.answer(LIST, 200, feed(good, good.replace("accession-number", "other"), *[good] * 98))
    found = sec.newest()
    assert (len(found.filings), found.unreadable, found.full) == (1, 1, True)


def test_a_list_with_nothing_on_it_is_an_answer(sec):
    sec.answer(LIST, 200, feed())
    assert (sec.newest().outcome, sec.newest().filings) == ("found", [])


@pytest.mark.parametrize(
    ("status", "body", "says"),
    [
        (200, b"<html><body>The site is down</body></html>", "could not be read"),
        (200, b"", "could not be read"),
        (200, b'<!DOCTYPE feed [<!ENTITY a "b">]>' + feed(), "could not be read"),
        (200, feed().decode().encode("utf-16"), "could not be read"),
        (503, b"", "The SEC answered 503"),
    ],
)
def test_a_list_that_is_not_one_could_not_be_asked_and_is_never_empty(sec, status, body, says):
    sec.answer(LIST, status, body)
    found = sec.newest()
    assert (found.outcome, found.quiet_seconds) == ("could_not_ask", None)
    assert says in found.detail


@pytest.mark.parametrize("status", [403, 429])
def test_a_refusal_quiets_every_reader_for_an_hour(sec, status):
    sec.answer(LIST, status, b"slow down")
    first = sec.newest()
    assert (first.outcome, first.quiet_seconds) == ("could_not_ask", 3600)

    sec.now += 600
    sent = len(sec.handler.seen)
    assert sec.newest().quiet_seconds == 3000
    assert sec.read().quiet_seconds == 3000
    assert sec.reader.filings("AAPL", date(2026, 1, 1)).outcome == "could_not_ask"
    assert len(sec.handler.seen) == sent, "nothing was sent"


def test_the_watch_and_the_other_readers_share_one_pace(sec):
    sec.newest()
    sec.read()
    sec.newest()
    assert sec.waits == pytest.approx([0.2, 0.2])


def test_a_long_read_of_older_filings_does_not_hold_the_watch_up(sec):
    with sec.reader._lock:
        assert sec.newest().outcome == "found"


def test_a_filing_is_read_from_its_own_xml_with_no_persons_name(sec):
    found = sec.read()

    assert (found.outcome, found.form) == ("found", "4")
    assert found.accepted_at == datetime(2026, 6, 2, 14, 15, 7, tzinfo=UTC)
    assert (found.issuer_cik, found.issuer_name) == (9900001, "Example & Sons Corp")
    assert found.symbol == "ZZEX"
    assert [o.model_dump() for o in found.owners] == [
        {"officer": False, "director": True, "ten_percent": False}
    ]
    (one,) = found.trades
    assert (one.code, one.acquired, one.shares, one.price) == (
        "P",
        True,
        Decimal("10000"),
        Decimal("30.50"),
    ), "and the table of options is not read"
    assert "Person" not in found.model_dump_json()


def test_flags_are_read_both_ways_and_a_price_in_a_footnote_is_not_zero(sec):
    sec.answer(
        DOCUMENT,
        200,
        submission(
            owners=owner("true", "false") + owner("0", "0", "1"),
            trades=trade(price="") + trade(code="S", way="D"),
        ),
    )
    found = sec.read()
    assert [(o.officer, o.director, o.ten_percent) for o in found.owners] == [
        (True, False, False),
        (False, False, True),
    ]
    assert [(t.code, t.acquired, t.price) for t in found.trades] == [
        ("P", True, None),
        ("S", False, Decimal("30.50")),
    ]


@pytest.mark.parametrize(
    "body",
    [
        b"<SEC-DOCUMENT>nothing in it",
        submission(before='<!DOCTYPE x [<!ENTITY e SYSTEM "file:///etc/passwd">]>'),
        submission(before="<open>"),
    ],
)
def test_a_filing_that_is_not_what_it_should_be_is_unreadable(sec, body):
    sec.answer(DOCUMENT, 200, body)
    assert sec.read().outcome == "unreadable"


def test_a_filing_not_there_yet_could_not_be_asked(sec):
    sec.answer(DOCUMENT, 404, b"")
    answer = sec.read()
    assert (answer.outcome, answer.quiet_seconds) == ("could_not_ask", None)


def test_with_no_contact_nothing_is_sent_and_a_bad_number_is_refused(sec, monkeypatch):
    monkeypatch.setattr(module, "SecFilings", lambda contact: pytest.fail("made a reader"))
    monkeypatch.setattr(module, "_readers", {})
    client = TestClient(app)
    monkeypatch.setenv("SEC_CONTACT_EMAIL", "")
    for path in ("newest", f"filing?cik=1&accession={ONE}"):
        refused = client.get(f"/market/insider/{path}")
        assert refused.status_code == 503
        assert "SEC_CONTACT_EMAIL" in refused.json()["detail"]
    assert client.get("/market/insider/filing?cik=1&accession=../../x").status_code == 422
    assert sec.handler.seen == []


@pytest.mark.parametrize(
    ("day", "opens", "closes"),
    [
        ("2026-06-02", "13:30", "20:00"),
        ("2026-12-02", "14:30", "21:00"),
        ("2026-11-27", "14:30", "18:00"),
        ("2026-06-06", None, None),
        ("2026-12-25", None, None),
    ],
)
def test_a_session_by_the_calendar(day, opens, closes):
    answer = TestClient(app).get("/market/session", params={"day": day}).json()

    def utc(text):
        return text and datetime.fromisoformat(text).astimezone(UTC).strftime("%H:%M")

    assert (utc(answer["opens_at"]), utc(answer["closes_at"])) == (opens, closes)


def alpaca(status, body):
    return AlpacaProvider(
        key="k",
        secret="s",
        base_url="https://data.test",
        transport=httpx.MockTransport(lambda _: httpx.Response(status, json=body)),
    )


def test_a_side_nobody_quotes_is_no_price_and_never_zero():
    body = {
        "AAPL": {
            "latestQuote": {"t": "2026-06-02T14:15:09.5Z", "bp": 189.2, "ap": 189.4},
            "latestTrade": {"t": "2026-06-02T14:15:01Z", "p": 189.3},
        },
        "MSFT": {
            "latestQuote": {"t": "2026-06-02T14:15:09Z", "bp": 0, "ap": 0},
            "latestTrade": {"t": "2026-06-02T13:59:00Z", "p": 412.05},
        },
    }
    aapl, msft = alpaca(200, body).live(["AAPL", "MSFT", "NOPE"])
    assert (aapl.bid, aapl.ask, aapl.price) == (
        Decimal("189.2"),
        Decimal("189.4"),
        Decimal("189.3"),
    )
    assert aapl.quoted_at == datetime(2026, 6, 2, 14, 15, 9, 500000, tzinfo=UTC)
    assert (aapl.source, aapl.feed) == ("alpaca", "iex")
    assert (msft.bid, msft.ask, msft.quoted_at, msft.price) == (None, None, None, Decimal("412.05"))

    with pytest.raises(MarketDataError):
        alpaca(429, {}).live(["AAPL"])


def test_live_quotes_from_the_fake_say_they_are_fake_and_off_is_a_503(monkeypatch):
    client = TestClient(app)
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "none")
    assert client.get("/market/live-quotes?symbols=AAPL").status_code == 503
    monkeypatch.setenv("MARKET_DATA_PROVIDER", "fake")
    (quote,) = client.get("/market/live-quotes?symbols=AAPL,PLANTRUST").json()["quotes"]
    assert (quote["ask"], quote["feed"]) == ("189.31", "fake")
    assert FakeProvider().live(["PLANTRUST"]) == []
