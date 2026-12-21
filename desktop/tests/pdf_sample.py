"""Two local PDF pages with opposite orientations and colours, no fonts or external resources."""
from pathlib import Path
import sys


def sample(root):
    data = bytearray(b"%PDF-1.4\n%SECRET\n")
    offsets = []
    def obj(body):
        offsets.append(len(data))
        data.extend((f"{len(offsets)} 0 obj\n{body}\nendobj\n").encode())
    obj("<< /Type /Catalog /Pages 2 0 R >>")
    obj("<< /Type /Pages /Count 2 /Kids [3 0 R 4 0 R] >>")
    for n, box in enumerate(["200 400", "400 200"],5):
        obj(f"<< /Type /Page /Parent 2 0 R /Resources << >> /MediaBox [0 0 {box}] /Contents {n} 0 R >>")
    for paint in ["1 0 0 rg 0 0 200 400 re f", "0 0 1 rg 0 0 400 200 re f"]:
        obj(f"<< /Length {len(paint)} >>\nstream\n{paint}\nendstream")
    xref = len(data)
    data.extend(b"xref\n0 7\n0000000000 65535 f \n")
    for offset in offsets:
        data.extend(f"{offset:010} 00000 n \n".encode())
    data.extend(f"trailer\n<< /Size 7 /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode())
    (root / "two pages.pdf").write_bytes(data)
    (root / "bad.pdf").write_bytes(b"%PDF-1.4\ninvalid")
    if sys.platform != "win32":
        (root / "link.pdf").symlink_to("two pages.pdf")


if __name__ == "__main__":
    sample(Path(sys.argv[1]))
