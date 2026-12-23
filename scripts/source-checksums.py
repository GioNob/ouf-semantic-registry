"""Refresh the existing CI manifest, optionally enrolling additional source paths."""
from hashlib import sha256
from pathlib import Path
import sys

root = Path(__file__).resolve().parents[1]
manifest = root / "evidence/source-checksums.txt"
paths = {line.split("  ", 1)[1] for line in manifest.read_text(encoding="utf-8").splitlines()}
paths.update(sys.argv[1:])
rows = []
for name in sorted(paths):
    path = (root / name).resolve()
    if not path.is_relative_to(root) or path == manifest:
        raise ValueError(name)
    # The source manifest covers text as checked out on Linux CI.
    data = path.read_bytes().replace(b"\r\n", b"\n")
    rows.append(f"{sha256(data).hexdigest()}  {name}\n")
manifest.write_text("".join(rows), encoding="utf-8", newline="\n")
