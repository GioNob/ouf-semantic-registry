#!/usr/bin/env python3
"""Refresh the frozen inventory, including new or modified sources in this checkout."""
from hashlib import sha256
from pathlib import Path
import subprocess

root = Path(__file__).resolve().parents[1]
output = root / "evidence/source-checksums.txt"


def files(*arguments):
    data = subprocess.check_output(["git", *arguments, "-z"], cwd=root)
    return {path for path in data.decode().split("\0") if path.startswith(("src/", "scripts/", "docs/"))}


paths = {line.split("  ", 1)[1] for line in output.read_text(encoding="utf-8").splitlines()}
paths.update(files("diff", "--name-only", "HEAD"))
paths.update(files("ls-files", "--others", "--exclude-standard"))
lines = []
for name in sorted(paths):
    data = (root / name).read_bytes()
    # Mirror the LF checkout used by sha256sum in CI, preserving binary fixtures.
    if b"\0" not in data:
        data = data.replace(b"\r\n", b"\n")
    lines.append(f"{sha256(data).hexdigest()}  {name}\n")
output.write_text("".join(lines), encoding="utf-8", newline="\n")
