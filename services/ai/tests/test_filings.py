"""Company filings (M13c). Every answer comes from a server on this machine, written here.

The SEC is never asked: it wants a contact, and that is the owner's own setting.
"""

import json
import threading
from datetime import UTC, date, datetime
from http.server import BaseHTTPRequestHandler, HTTPServer

import pytest
from fastapi.testclient import TestClient

from finances_ai import symbols_api
from finances_ai.app import app
from finances_ai.market import filings as module
from finances_ai.market.filings import SecFilings, filings_from_env, filings_off

CONTACT = "reader@example.invalid"
SINCE = date(2026, 1, 1)
TICKERS = {
    "0": {"cik_str": 320193, "ticker": "AAPL", "title": "Apple Inc."},
    "1": {"cik_str": 789019, "ticker": "MSFT", "title": "Microsoft Corp"},
    "2": {"cik_str": 1067983, "ticker": "BRK-B", "title": "Example with classes"},
}
# accession, filed, accepted, form, items, document
ROWS = [
    (
        "0000320193-26-000024",
        "2026-11-02",
        "2026-11-02T21:30:23.000Z",
        "8-K",
        "2.02,9.01",
        "aapl-20261102.htm",
    ),
    (
        "0000320193-26-000030",
        "2026-11-05",
        "2026-11-05T23:30:00.000Z",
        "4",
        "",
        "xslF345X06/form4.xml",
    ),
    (
        "0000320193-25-000001",
        "2025-12-31",
        "2025-12-31T21:30:23.000Z",
        "10-K",
        "",
        "aapl-20251231.htm",
    ),
]


def submissions(rows=ROWS):
    names = (
        "accessionNumber",
        "filingDate",
        "acceptanceDateTime",
        "form",
        "items",
        "primaryDocument",
    )
    recent = {name: [row[i] for row in rows] for i, name in enumerate(names)}
    return {"cik": "320193", "name": "Apple Inc.", "filings": {"recent": recent, "files": []}}


class Sec(BaseHTTPRequestHandler):
    answers: dict = {}
    seen: list = []

    def do_GET(self):
        self.seen.append((self.path, dict(self.headers)))
        status, body = self.answers.get(self.path, (404, "not here"))
        payload = (body if isinstance(body, str) else json.dumps(body)).encode()
        self.send_response(status)
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *_):
        pass


MAP = "/files/company_tickers.json"
AAPL = "/submissions/CIK0000320193.json"


class Local:
    """The stand-in, a reader pointed at it, and a clock moved by hand."""

    def __init__(self):
        self.handler = type(
            "H", (Sec,), {"seen": [], "answers": {MAP: (200, TICKERS), AAPL: (200, submissions())}}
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

    def ask(self, symbol="AAPL"):
        return self.reader.filings(symbol, SINCE)

    def answer(self, path, status, body):
        self.handler.answers[path] = (status, body)

    @property
    def paths(self):
        return [path for path, _ in self.handler.seen]


@pytest.fixture
def sec():
    local = Local()
    yield local
    local.server.shutdown()
    local.server.server_close()


def test_filings_are_read_newest_first_with_their_links(sec):
    found = sec.ask()

    assert (found.outcome, found.source, found.cik) == ("found", "sec", 320193)
    assert [f.form for f in found.filings] == ["4", "8-K"], (
        "the one from before the day is left out"
    )
    insider, results = found.filings
    assert results.filed_on == date(2026, 11, 2)
    assert results.accepted_at == datetime(2026, 11, 2, 21, 30, 23, tzinfo=UTC)
    assert results.items == ["2.02", "9.01"]
    assert (results.kind, results.words) == ("results", ["results"])
    assert results.accession_number == "0000320193-26-000024"
    assert results.url == (
        "https://www.sec.gov/Archives/edgar/data/320193/000032019326000024/aapl-20261102.htm"
    )
    assert (insider.kind, insider.words, insider.items) == ("insider", ["insider filing"], [])
    assert insider.url.endswith("/000032019326000030/xslF345X06/form4.xml")
    assert sec.paths == [MAP, AAPL]


def test_the_user_agent_is_the_client_and_the_contact_and_nothing_else(sec):
    sec.ask()
    for _, headers in sec.handler.seen:
        assert headers["User-Agent"] == f"filings-reader {CONTACT}"
        others = {k: v for k, v in headers.items() if k != "User-Agent"}
        assert set(others) == {"Host", "Accept", "Accept-Encoding", "Connection"}
        assert CONTACT not in str(others)


def test_a_ticker_the_sec_does_not_list_is_a_clean_no(sec):
    answer = sec.ask("VFINX")
    assert (answer.outcome, answer.detail, answer.filings) == ("not_carried", None, [])
    assert sec.paths == [MAP]


def test_a_class_of_share_is_found_under_the_secs_spelling(sec):
    sec.answer("/submissions/CIK0001067983.json", 200, submissions())
    assert sec.ask("BRK.B").outcome == "found"


def test_nothing_since_the_day_is_its_own_answer(sec):
    sec.answer(AAPL, 200, submissions(ROWS[2:]))
    assert sec.ask().outcome == "nothing_in_range"


def test_the_list_of_companies_is_kept_for_a_day(sec):
    sec.ask()
    sec.now += 23 * 3600
    sec.ask()
    assert sec.paths.count(MAP) == 1
    sec.now += 3600
    sec.ask()
    assert sec.paths.count(MAP) == 2


def test_no_more_than_five_requests_a_second(sec):
    for _ in range(3):
        sec.ask()
    # Four requests with no time passing between them, so three waits.
    assert sec.waits == pytest.approx([0.2] * 3)


@pytest.mark.parametrize(
    ("status", "body", "says"),
    [
        (404, "not here", "The SEC answered 404"),
        (500, "", "The SEC answered 500"),
        (301, "", "The SEC answered 301"),
        (200, "{not json", "could not be read"),
        (200, [], "could not be read"),
        (200, {"filings": {}}, "could not be read"),
        (200, {"filings": {"recent": {"accessionNumber": ["x"]}}}, "could not be read"),
        (200, submissions([("x", *ROWS[0][1:])]), "could not be read"),
        (200, submissions([(ROWS[0][0], "soon", *ROWS[0][2:])]), "could not be read"),
    ],
)
def test_trouble_with_a_companys_list_is_could_not_ask_and_never_a_no(sec, status, body, says):
    sec.answer(AAPL, status, body)
    answer = sec.ask()
    assert answer.outcome == "could_not_ask"
    assert says in answer.detail
    assert answer.filings == []


def test_arrays_of_different_lengths_are_not_paired_up(sec):
    body = submissions()
    body["filings"]["recent"]["form"].pop()
    sec.answer(AAPL, 200, body)
    assert sec.ask().outcome == "could_not_ask"


@pytest.mark.parametrize("body", [{}, {"0": {"ticker": "AAPL"}}, {"0": "AAPL"}])
def test_a_list_of_companies_that_cannot_be_read_says_no_to_nobody(sec, body):
    sec.answer(MAP, 200, body)
    assert sec.ask().outcome == "could_not_ask"
    assert sec.ask("NOPE").outcome == "could_not_ask"


@pytest.mark.parametrize("status", [429, 403])
def test_a_refusal_is_left_alone_for_an_hour(sec, status):
    sec.answer(AAPL, status, "slow down")
    first = sec.ask()
    assert (first.outcome, first.detail) == (
        "could_not_ask",
        f"The SEC refused the request ({status})",
    )

    sec.answer(AAPL, 200, submissions())
    before = len(sec.paths)
    sec.now += 3500
    assert sec.ask().outcome == "could_not_ask"
    assert len(sec.paths) == before, "nothing was sent"
    sec.now += 101
    assert sec.ask().outcome == "found"


def test_a_server_that_is_not_there_could_not_be_asked():
    server = HTTPServer(("127.0.0.1", 0), Sec)
    gone = f"http://127.0.0.1:{server.server_port}"
    server.server_close()
    answer = SecFilings(CONTACT, gone, gone).filings("AAPL", SINCE)
    assert answer.outcome == "could_not_ask"
    assert "could not be reached" in answer.detail


@pytest.mark.parametrize(
    ("form", "items", "kind", "words"),
    [
        ("8-K", "2.02,9.01", "results", ["results"]),
        ("8-K", "7.01,2.02,9.01", "results", ["results", "Regulation FD disclosure"]),
        ("8-K", "1.01,9.01", "event", ["entry into a material definitive agreement"]),
        ("8-K", "1.03", "event", ["bankruptcy or receivership"]),
        ("8-K", "2.06", "event", ["material impairments"]),
        (
            "8-K/A",
            "4.02,9.01",
            "event",
            ["non-reliance on previously issued financial statements"],
        ),
        ("8-K", "3.03,8.01", "event", ["8-K item 3.03", "other events"]),
        ("8-K", "9.01", "event", ["8-K item 9.01"]),
        ("8-K", "", "event", []),
        ("10-Q", "", "quarterly_report", ["quarterly report"]),
        ("10-K/A", "", "annual_report", ["annual report"]),
        ("4", "", "insider", ["insider filing"]),
        ("4/A", "", "insider", ["insider filing"]),
        ("SC 13G/A", "", "large_holder", ["large holder"]),
        ("SCHEDULE 13D", "", "large_holder", ["large holder"]),
        ("424B2", "", "other", []),
        ("40-F", "", "other", []),
    ],
)
def test_what_a_filing_is_in_words(sec, form, items, kind, words):
    sec.answer(AAPL, 200, submissions([(*ROWS[0][:3], form, items, "a.htm")]))
    filing = sec.ask().filings[0]
    assert (filing.form, filing.kind, filing.words) == (form, kind, words)


@pytest.mark.parametrize("document", ["", "../../evil.htm", "a.htm?x=1", "//other.example/x"])
def test_a_document_with_no_plain_name_has_no_link(sec, document):
    sec.answer(AAPL, 200, submissions([(*ROWS[0][:5], document)]))
    assert sec.ask().filings[0].url is None


def test_with_no_contact_it_is_off_and_nothing_is_sent(sec, monkeypatch):
    made = []

    def pointed_here(contact):
        made.append(contact)
        return SecFilings(contact, sec.url, sec.url)

    monkeypatch.setattr(module, "SecFilings", pointed_here)
    monkeypatch.setattr(module, "_readers", {})
    client = TestClient(app)
    ask = {"symbol": "aapl", "since": "2026-01-01"}

    for contact in ("", "   ", "not an address", "a@b.invalid\r\nX-More: 1"):
        monkeypatch.setenv("SEC_CONTACT_EMAIL", contact)
        refused = client.get("/market/symbols/filings", params=ask)
        assert refused.status_code == 503
        assert "SEC_CONTACT_EMAIL" in refused.json()["detail"]
        assert client.get("/market/status").json()["filings_off"] == refused.json()["detail"]
    assert (made, sec.handler.seen) == ([], [])

    # And with one, the same address answers, from the stand-in.
    monkeypatch.setenv("SEC_CONTACT_EMAIL", CONTACT)
    answer = client.get("/market/symbols/filings", params=ask).json()
    assert (answer["symbol"], answer["outcome"], len(answer["filings"])) == ("AAPL", "found", 2)
    assert client.get("/market/status").json()["filings_off"] is None


# ---------- results days, years back ----------

OLDER = "CIK0000320193-submissions-{:03d}.json"
FROM = date(2016, 1, 1)
UNTIL = date(2026, 12, 30)


def results_row(day, number, form="8-K", items="2.02,9.01"):
    return (
        f"0000320193-{day[2:4]}-{number:06d}",
        day,
        f"{day}T21:30:00.000Z",
        form,
        items,
        "r.htm",
    )


def arrays(rows):
    return submissions(rows)["filings"]["recent"]


def with_older(sec, *files):
    """Each file is its first day, its last day and its rows, the newest file first."""
    body = submissions()
    for i, (first, last, rows) in enumerate(files, 1):
        name = OLDER.format(i)
        body["filings"]["files"].append(
            {"name": name, "filingCount": len(rows), "filingFrom": first, "filingTo": last}
        )
        sec.answer(f"/submissions/{name}", 200, arrays(rows))
    sec.answer(AAPL, 200, body)
    return body


def test_results_days_are_read_from_the_older_lists_those_days_are_in_and_no_other(sec):
    with_older(
        sec,
        (
            "2018-06-01",
            "2025-06-30",
            [
                results_row("2025-05-01", 1),
                results_row("2020-01-28", 2, items="7.01,2.02"),
                results_row("2020-01-29", 3, form="8-K/A"),
                results_row("2019-03-01", 4, items="5.02"),
                results_row("2019-02-01", 5, form="10-Q", items=""),
            ],
        ),
        (
            "2015-01-01",
            "2018-06-01",
            [
                # On two lists, and one filing all the same.
                results_row("2020-01-28", 2, items="7.01,2.02"),
                results_row("2016-01-26", 6),
                results_row("2015-10-27", 7),
            ],
        ),
        ("2004-01-01", "2014-12-31", [results_row("2010-01-25", 8)]),
    )
    found = sec.reader.results("AAPL", FROM, UNTIL)

    assert (found.outcome, found.cik, found.since) == ("found", 320193, FROM)
    assert [f.filed_on.isoformat() for f in found.filings] == [
        "2026-11-02",
        "2025-05-01",
        "2020-01-28",
        "2016-01-26",
    ]
    assert {f.kind for f in found.filings} == {"results"}
    assert found.filings[-1].accepted_at == datetime(2016, 1, 26, 21, 30, tzinfo=UTC)
    assert sec.paths == [
        MAP,
        AAPL,
        f"/submissions/{OLDER.format(1)}",
        f"/submissions/{OLDER.format(2)}",
    ]
    assert all(h["User-Agent"] == f"filings-reader {CONTACT}" for _, h in sec.handler.seen)
    assert sec.waits == pytest.approx([0.2] * 3)


def test_a_company_with_many_lists_is_read_a_few_at_a_time_and_says_how_far_it_got(sec):
    years = range(2025, 2015, -1)
    with_older(sec, *((f"{y}-01-01", f"{y}-12-31", [results_row(f"{y}-02-01", y)]) for y in years))
    first = sec.reader.results("AAPL", FROM, UNTIL)
    assert first.since == date(2020, 1, 1), "six lists, 2025 back to 2020"
    assert [f.filed_on.year for f in first.filings] == [2026, 2025, 2024, 2023, 2022, 2021, 2020]

    rest = sec.reader.results("AAPL", FROM, date(2019, 12, 31))
    assert rest.since == FROM
    assert [f.filed_on.year for f in rest.filings] == [2019, 2018, 2017, 2016]


def test_a_slow_answer_stops_early_but_always_gets_one_list_further(sec):
    with_older(sec, *((f"{y}-01-01", f"{y}-12-31", []) for y in (2025, 2024, 2023)))
    ordinary = sec.reader._read

    def slow(url):
        sec.now += 16
        return ordinary(url)

    sec.reader._read = slow
    answer = sec.reader.results("AAPL", FROM, date(2025, 12, 31))
    assert (answer.outcome, answer.since) == ("nothing_in_range", date(2025, 1, 1))


def test_an_older_list_that_cannot_be_had_is_could_not_ask_and_never_a_shorter_answer(sec):
    body = with_older(sec, ("2016-01-01", "2025-06-30", [results_row("2020-01-28", 2)]))
    older = f"/submissions/{OLDER.format(1)}"
    for status, answer in ((500, ""), (200, {}), (200, {"accessionNumber": ["x"]})):
        sec.answer(older, status, answer)
        got = sec.reader.results("AAPL", FROM, UNTIL)
        assert (got.outcome, got.filings) == ("could_not_ask", [])

    # The name goes into an address, so one of another shape is not followed.
    body["filings"]["files"][0]["name"] = "../files/other.json"
    before = len(sec.paths)
    assert sec.reader.results("AAPL", FROM, UNTIL).outcome == "could_not_ask"
    assert sec.paths[before:] == [AAPL]


def test_no_results_and_no_such_company_are_two_clean_answers(sec):
    sec.answer(AAPL, 200, submissions(ROWS[1:]))
    none = sec.reader.results("AAPL", FROM, UNTIL)
    assert (none.outcome, none.since, none.detail) == ("nothing_in_range", FROM, None)
    assert sec.reader.results("VFINX", FROM, UNTIL).outcome == "not_carried"


def test_results_days_are_off_with_no_contact_and_refuse_days_the_wrong_way_round(monkeypatch):
    client = TestClient(app)
    ask = {"symbol": "aapl", "since": "2016-01-01", "until": "2026-01-01"}
    monkeypatch.setenv("SEC_CONTACT_EMAIL", "")
    off = client.get("/market/symbols/filings/results", params=ask)
    assert off.status_code == 503
    assert "SEC_CONTACT_EMAIL" in off.json()["detail"]
    backwards = client.get("/market/symbols/filings/results", params={**ask, "until": "2015-01-01"})
    assert backwards.status_code == 422


def test_one_reader_is_kept_so_its_pace_and_its_tickers_are():
    environ = {"SEC_CONTACT_EMAIL": CONTACT}
    assert filings_off(environ) is None
    assert filings_from_env(environ) is filings_from_env(environ)
    assert symbols_api.filings_from_env is filings_from_env
