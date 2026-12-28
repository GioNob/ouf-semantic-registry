"""Refresh the frozen source inventory, optionally including new repository paths."""

import argparse
import hashlib
from pathlib import Path
import subprocess


ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "evidence/source-checksums.txt"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="verify without writing")
    parser.add_argument("include", nargs="*", help="additional paths relative to the repository root")
    args = parser.parse_args()
    previous = MANIFEST.read_text(encoding="utf-8")
    paths = {line.split("  ", 1)[1] for line in previous.splitlines()}
    paths.update(args.include)
    names = sorted(paths)
    # Match the LF checkout used by CI. Ask Git which files are byte-frozen.
    attrs = subprocess.run(
        ["git", "check-attr", "--stdin", "-z", "text"], cwd=ROOT, check=True,
        input="".join(name + "\0" for name in names).encode(), stdout=subprocess.PIPE,
    ).stdout.split(b"\0")
    lines = []
    for name, attr in zip(names, attrs[2::3], strict=True):
        path = (ROOT / name).resolve()
        if not path.is_relative_to(ROOT) or path == MANIFEST or path.relative_to(ROOT).as_posix() != name:
            parser.error(f"Invalid source path {name!r}")
        data = path.read_bytes()
        if attr != b"unset" and b"\0" not in data:
            data = data.replace(b"\r\n", b"\n")
        lines.append(f"{hashlib.sha256(data).hexdigest()}  {name}\n")
    result = "".join(lines)
    if args.check:
        if result != previous:
            raise SystemExit("Source checksums differ")
    else:
        MANIFEST.write_bytes(result.encode("utf-8"))
    print(f"{len(paths)} source checksums")


if __name__ == "__main__":
    main()
