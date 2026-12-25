"""The text layer of a PDF statement, as lines whose columns still line up.

``pypdf`` in layout mode writes each page as fixed-width text: two figures printed at the same right
edge end at the same character. The width of a character is worked out for each page, so a position
means something only beside other positions on its own page.

Nothing here looks at a picture. A scan has no text to find, and is refused with a sentence that
says so, because an empty result would look like a month in which nothing happened.
"""

from __future__ import annotations

import io
import logging
from dataclasses import dataclass

from pypdf import PasswordType, PdfReader
from pypdf.errors import DependencyError

# The API's own limit on an upload, held here too because the size of a PDF says little about the
# work in it. A hundred pages is years of a household's statements, or a very busy month.
MAX_BYTES = 10 * 1024 * 1024
MAX_PAGES = 100
# Far wider than any page; it bounds what one absurd line can cost.
MAX_LINE_LENGTH = 2_000

# The marker may follow a few stray bytes; readers have always looked in the first kilobyte.
_SNIFF = 1024

# pypdf reports odd fonts and offsets as it goes. None of that is for a person, and some of it
# quotes the file, which docs/SECURITY.md keeps out of the log.
logging.getLogger("pypdf").setLevel(logging.CRITICAL)


class PdfParseError(ValueError):
    """Raised when a PDF cannot be read as a statement. The message is written for a person."""


@dataclass(frozen=True)
class Line:
    page: int
    # Counted over the lines that have text, from 1: what a person would count on the page.
    number: int
    text: str
    # Whether white space separates it from the line above.
    after_gap: bool

    @property
    def where(self) -> str:
        return f"page {self.page}, line {self.number}"


def looks_like_pdf(content: bytes) -> bool:
    return b"%PDF-" in content[:_SNIFF]


def read_lines(content: bytes) -> tuple[list[Line], list[str]]:
    """Every line of text in the file, and a note for each page that could not be read."""
    if len(content) > MAX_BYTES:
        raise PdfParseError("This PDF is larger than 10 MB, which no statement is.")
    if not looks_like_pdf(content):
        raise PdfParseError("This file is named as a PDF and is not one.")

    pages = _open(content)
    lines: list[Line] = []
    notes: list[str] = []
    pictures = 0
    for number, page in enumerate(pages, start=1):
        try:
            text = page.extract_text(extraction_mode="layout")
        except Exception as exc:  # pypdf raises a wide family over a page it cannot follow
            notes.append(f"page {number} could not be read ({type(exc).__name__}).")
            continue
        found = _lines_of(number, text)
        if not found and _has_picture(page):
            pictures += 1
            notes.append(f"page {number} is a picture with no text in it, so nothing was read.")
        lines.extend(found)

    if not lines:
        if pictures:
            raise PdfParseError(
                "This PDF is a picture of a statement with no text in it, as a scan is, so there "
                "is nothing to read. Download the statement from the bank's site instead."
            )
        raise PdfParseError("No transactions were found in this PDF. It has no text in it.")
    return lines, notes


def _open(content: bytes) -> list:
    try:
        reader = PdfReader(io.BytesIO(content))
        # Many banks lock a statement against editing and leave it open to anyone: the password is
        # then an empty one.
        if reader.is_encrypted and reader.decrypt("") == PasswordType.NOT_DECRYPTED:
            raise PdfParseError(
                "This PDF is locked with a password. Open it, save a copy without the password "
                "(Print, then Save as PDF), and import the copy."
            )
        count = len(reader.pages)
        if count > MAX_PAGES:
            raise PdfParseError(
                f"This PDF has {count} pages, and at most {MAX_PAGES} are read at once. Import one "
                "statement at a time."
            )
        return list(reader.pages)
    except PdfParseError:
        raise
    except (DependencyError, NotImplementedError) as exc:
        raise PdfParseError(
            "This PDF is encrypted in a way that cannot be read here. Open it, save a copy (Print, "
            "then Save as PDF), and import the copy."
        ) from exc
    except Exception as exc:
        # The class name and not the message, which can quote the bytes it choked on.
        raise PdfParseError(
            f"This PDF is damaged and could not be opened ({type(exc).__name__})."
        ) from exc


def _lines_of(page: int, text: str) -> list[Line]:
    lines: list[Line] = []
    gap = True
    for raw in text.splitlines():
        # No-break spaces and tabs are spaces to the eye, and columns are counted by the eye.
        line = raw.replace("\u00a0", " ").replace("\t", " ").rstrip()[:MAX_LINE_LENGTH]
        if not line.strip():
            gap = True
            continue
        lines.append(Line(page=page, number=len(lines) + 1, text=line, after_gap=gap))
        gap = False
    return lines


def _has_picture(page) -> bool:
    try:
        objects = page["/Resources"]["/XObject"]
        return any(objects[name].get("/Subtype") in ("/Image", "/Form") for name in objects)
    except (KeyError, TypeError, AttributeError):
        return False
