"""Require actual Surefire results for every E1 suite requested by the workflow."""
from pathlib import Path
import sys
import xml.etree.ElementTree as ET

for suite in sys.argv[1:]:
    report, = Path("target/surefire-reports").glob(f"TEST-*.{suite}.xml")
    root = ET.parse(report).getroot()
    cases = root.findall("testcase")
    if not cases or len(cases) != int(root.attrib["tests"]) or any(
        int(root.attrib[field]) for field in ("skipped", "errors", "failures")
    ):
        raise SystemExit(f"{suite} incomplete or unsuccessful")
    print(f"{suite} passed {len(cases)} tests")
