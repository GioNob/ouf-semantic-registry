"""Offline inventory and comparison against a single Maven invocation's console output."""
import argparse
import csv
import hashlib
import io
import json
from collections import Counter
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[1] / "contracts"


def check(ok, label):
    if not ok:
        raise ValueError(label)


def members(pairs):
    check(len(dict(pairs)) == len(pairs), "duplicate key")
    return dict(pairs)


def ordered(x):
    if isinstance(x, dict):
        return {k: ordered(x[k]) for k in sorted(x, key=lambda s: s.encode("utf-16-be"))}
    if isinstance(x, list):
        return [ordered(i) for i in x]
    if type(x) in (float, int):
        check(type(x) is int and abs(x) < 2**53, "unsafe number")
    return x


def digest(b):
    return "sha256:" + hashlib.sha256(b).hexdigest()


def H(x):
    return digest(json.dumps(ordered(x), ensure_ascii=False, separators=(",", ":"), allow_nan=False).encode())


def read(path):
    return json.loads(path.read_text(encoding="utf-8"), object_pairs_hook=members)


def inventory(root, original):
    hashes = read(root / "impronte.json")
    files = {f.relative_to(root).as_posix(): f for f in root.rglob("*.json") if f.name != "impronte.json"}
    # CSV-130 pins the exact bytes of its schemas and examples in a separate inventory.
    manifest = root / "csv-130/impronte.json"
    check(digest(manifest.read_bytes()) == "sha256:57ee5e8d5aec09c7101cbd8caabb33cc6ca0bcbffb425182605c5cfa112adee3",
          "CSV-130 manifest")
    csv = read(manifest)
    check(len(csv) == 6, "CSV-130 inventory")
    for name, expected in csv.items():
        relative = name if name.endswith(".schema.json") else "csv-130/" + name
        check(digest(files.pop(relative).read_bytes()) == expected, relative)
    check(len(hashes) == 52 and files.keys() == hashes.keys(), "inventory")
    for name, file in files.items():
        actual = digest(file.read_bytes()) if name == "geometry-vectors.json" else H(read(file))
        check(actual == hashes[name], name)
    if original:
        for folder, version in (("contratto", "v1"), ("contratto-v2", "v2")):
            base = original / folder
            copy = ROOT / ("ouf.row-model." + version)
            names = {p.relative_to(base) for p in base.rglob("*.json")}
            check(names == {p.relative_to(copy) for p in copy.rglob("*.json")}, folder)
            for name in names:
                check((base / name).read_bytes() == (copy / name).read_bytes(), str(name))
            print(f"{version} identical JSON files = {len(names)}")


def verify(case, catalog):
    model = case["model"]
    source = model["source"]
    binding = model["result"]["binding"]
    check(model["catalog"]["hash"] == H(catalog), "catalog")
    check(source["schemaHash"] == H({k: source[k] for k in ("schemaVersion", "projection")}), "schema")
    check(binding == dict(profileHash=H(source), planHash=H(model["plan"]),
                          basisHash=H({k: v for k, v in model.items() if k != "result"})), "binding")
    if source["mode"] == "CSV":
        raw = case["input"]["csv"]
        obs = source["observed"]
        check(digest(raw.encode()) == obs["fileHash"], "csv")
        rows = list(csv.DictReader(io.StringIO(raw), delimiter=source["projection"]["delimiter"]))
        check(len(rows) == obs["rowCount"], "rowCount")
        for field, counts in obs["columns"].items():
            histogram = Counter(row[field] for row in rows if row[field] != "")
            check(counts == dict(nullCount=len(rows)-sum(histogram.values()), distinctCount=len(histogram),
                                 frequenciesHash=H(histogram)), "frequencies")
    else:
        check("csv" not in case["input"] and "observed" not in source, "instances")
    expected = case["expected"]
    rules = model["result"]["rules"]
    check(expected["errors"] == [r["counterexample"] for r in rules if r["status"] == "FAIL"], "errors")
    check([o["controllo"] for o in expected["obligations"]] ==
          [r["obligation"] for r in rules if r["status"] == "DEFERRED"], "obligations")
    return expected["verification"], len(expected["errors"]), len(expected["obligations"])


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--original", type=Path, help="read-only sprint directory")
    parser.add_argument("--maven-log", type=Path, help="one complete successful test invocation")
    args = parser.parse_args()
    root = ROOT / "ouf.row-model.v2"
    inventory(root, args.original)
    print("H v2 = 51/51, geometry-vectors.json SHA-256 verified")
    expected = {}
    for version, count in (("v1", 8), ("v2", 10)):
        base = ROOT / ("ouf.row-model." + version)
        cases = {p.stem: read(p) for p in (base / "casi-riferimento").glob("*.json")}
        check(len(cases) == count, "case inventory")
        for name, case in sorted(cases.items()):
            expected[version + "/" + name] = verify(case, read(base / "catalogo.json"))
        examples = base / "esempi"
        reasons = read(examples / "motivi.json")
        check(reasons.keys() == {p.name for p in examples.glob("no-*.json")}, "negative inventory")
        positives = [p for p in examples.glob("*.json") if p.name not in reasons and p.name != "motivi.json"]
        for p in positives:
            if p.stem in cases:
                check(read(p) == cases[p.stem]["model"], "example drift")
        print(version, "positive", len(positives), "negative", len(reasons))
    intent = read(root / "intento.json")
    check(intent["reconcile"]["requestHash"] == H(["PROPOSE", intent["propose"]]), "intent")
    first = cases["prima"]["model"]["result"]["binding"]
    check(first["basisHash"] == intent["propose"]["basisHash"] ==
          cases["rettifica"]["model"]["plan"]["change"]["previousBasisHash"], "revision")
    for lot in ("sintetico", "duplicato"):
        data = read(root / f"lotto-{lot}.json")
        check([r["tono"] for r in data["records"]] == [r["original"] for r in data["expected"]], lot)
    print("profileHash prima", first["profileHash"])
    print("pairsHash", H([dict(code="01", description="Blu"), dict(code="02", description="Verde")]))
    observations = {}
    if args.maven_log:
        log = args.maven_log.read_text(encoding="utf-8")
        check(log.count("BUILD SUCCESS") == 1 and "BUILD FAILURE" not in log, "incomplete Maven run")
        for key, wanted, actual, status, errors, deferred in re.findall(
                r"PARITY \| ([\w/-]+) \| (\w+) \| (\w+) \| (=|DIFF) \| errors=(\d+) deferred=(\d+)", log):
            check(key in expected and wanted == expected[key][0], key)
            # Several delivery scenarios exercise the same reference vector.
            result = actual, int(errors), int(deferred)
            check(observations.setdefault(key, result) == result, key)
            check(status == "=", key)
        check(observations.keys() == expected.keys(), "incomplete Java matrix")
    print("| Case | Python f286425 / errors / deferred | Java | Delta |")
    print("|---|---|---|---|")
    for name, row in expected.items():
        obs = observations.get(name)
        fmt = lambda values: " / ".join(map(str, values)) if values else "N/D"
        delta = "=" if obs == row else "DIFF" if obs else "N/D"
        print(f"| {name} | {fmt(row)} | {fmt(obs)} | {delta} |")
    if observations:
        check(observations == expected, "Java drift")


if __name__ == "__main__":
    main()
