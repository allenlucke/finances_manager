"""Small PDFs written by hand, so no statement fixture is ever a file and none is ever real.

A page is a list of texts at positions, in points from the top left, in Helvetica: proportional
letters and right-aligned figures, because that is what makes a real statement's columns hard to
keep apart. ``to_right`` places a figure by its right edge, as a bank does.
"""

from __future__ import annotations

from dataclasses import dataclass, field

# Helvetica's own widths for what a money figure is made of, in thousandths of the font size.
_NARROW = {" ": 278, ",": 278, ".": 278, "-": 333, "(": 333, ")": 333}


@dataclass
class Page:
    texts: list[tuple[float, float, float, str]] = field(default_factory=list)
    y: float = 40

    def at(self, x: float, text: str, size: float = 9) -> Page:
        self.texts.append((x, self.y, size, text))
        return self

    def to_right(self, x: float, text: str, size: float = 9) -> Page:
        width = sum(_NARROW.get(ch, 556) for ch in text) * size / 1000
        return self.at(x - width, text, size)

    def down(self, points: float = 12) -> Page:
        self.y += points
        return self

    def line(self, *cells: tuple[float, str]) -> Page:
        """One line, then down. A negative x is a right edge: ``(-560, "84.31")``."""
        for x, text in cells:
            if x < 0:
                self.to_right(-x, text)
            else:
                self.at(x, text)
        return self.down()


def make_pdf(
    pages: list[Page], *, image_on: tuple[int, ...] = (), extra_trailer: str = ""
) -> bytes:
    """The pages as a PDF file. ``image_on`` puts a one-pixel picture on those pages (from 0)."""
    objects: list[bytes] = [b"", b"", b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    objects.append(
        b"<< /Type /XObject /Subtype /Image /Width 1 /Height 1 /ColorSpace /DeviceGray "
        b"/BitsPerComponent 8 /Length 1 >>\nstream\n\x00\nendstream"
    )
    kids = []
    for index, page in enumerate(pages):
        body = "".join(
            f"BT /F1 {size} Tf 1 0 0 1 {x:.2f} {792 - y:.2f} Tm ({_escaped(text)}) Tj ET\n"
            for x, y, size, text in page.texts
        )
        picture = ""
        if index in image_on:
            body += "q 500 0 0 700 50 50 cm /Im1 Do Q\n"
            picture = "/XObject << /Im1 4 0 R >> "
        stream = body.encode("latin-1")
        objects.append(b"<< /Length %d >>\nstream\n" % len(stream) + stream + b"endstream")
        content = len(objects)
        objects.append(
            (
                "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
                f"/Resources << /Font << /F1 3 0 R >> {picture}>> /Contents {content} 0 R >>"
            ).encode()
        )
        kids.append(f"{len(objects)} 0 R")
    objects[0] = b"<< /Type /Catalog /Pages 2 0 R >>"
    objects[1] = f"<< /Type /Pages /Kids [{' '.join(kids)}] /Count {len(kids)} >>".encode()

    out = bytearray(b"%PDF-1.4\n")
    offsets = []
    for number, body in enumerate(objects, start=1):
        offsets.append(len(out))
        out += b"%d 0 obj\n" % number + body + b"\nendobj\n"
    start = len(out)
    out += b"xref\n0 %d\n0000000000 65535 f \n" % (len(objects) + 1)
    out += b"".join(b"%010d 00000 n \n" % offset for offset in offsets)
    out += (
        f"trailer\n<< /Size {len(objects) + 1} /Root 1 0 R {extra_trailer}>>\n"
        f"startxref\n{start}\n%%EOF\n"
    ).encode()
    return bytes(out)


def _escaped(text: str) -> str:
    return text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
