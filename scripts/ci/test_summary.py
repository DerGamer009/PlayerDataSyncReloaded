#!/usr/bin/env python3
"""Turns the JUnit XML of every module into a Markdown table for the job summary.

    python3 scripts/ci/test_summary.py >> "$GITHUB_STEP_SUMMARY"
"""
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

rows, failures = [], []
for xml in sorted(ROOT.glob("**/build/test-results/test/*.xml")):
    suite = ET.parse(xml).getroot()
    module = xml.relative_to(ROOT).parts[0]
    tests, failed = int(suite.get("tests", 0)), int(suite.get("failures", 0)) + int(suite.get("errors", 0))
    skipped = int(suite.get("skipped", 0))
    rows.append((module, suite.get("name", "").rsplit(".", 1)[-1], tests, failed, skipped, float(suite.get("time", 0))))
    for case in suite.iter("testcase"):
        for bad in list(case.findall("failure")) + list(case.findall("error")):
            msg = (bad.get("message") or "").splitlines()[0][:200] if bad.get("message") else ""
            failures.append(f"- `{case.get('classname', '').rsplit('.', 1)[-1]}.{case.get('name')}`: {msg}")

print("## Tests\n")
if not rows:
    print("No test results found (the build may have stopped before the tests).")
else:
    total = sum(r[2] for r in rows)
    failed = sum(r[3] for r in rows)
    print(f"**{total - failed} of {total} passed**" + (f", {failed} failed" if failed else "") + "\n")
    print("| Module | Class | Tests | Failed | Skipped | Time |")
    print("|---|---|---:|---:|---:|---:|")
    for m, c, t, f, s, sec in rows:
        print(f"| {m} | {c} | {t} | {f} | {s} | {sec:.1f} s |")
    if failures:
        print("\n### Failures\n")
        print("\n".join(failures))
