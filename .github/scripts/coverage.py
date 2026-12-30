#!/usr/bin/env python3
"""Works out test coverage and the number of tests for the README's badges (coverage.yml).

    coverage.py java <out.json>              from the JaCoCo and Surefire reports of every module
    coverage.py web <out.json>               from Vitest's coverage summary and JUnit reports
    coverage.py badges <out-dir> <part>...   adds the parts up, prints a summary, and writes the badges' files

Run from the repository root. A missing report is an error, not a coverage of 0.
"""

import csv
import json
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

MODULES = ["common", "importer/mny", "server"]


def tests_run(reports):
    """The tests in these JUnit reports that ran (not skipped)."""
    if not reports:
        sys.exit("no test reports found")
    total = 0
    for report in reports:
        root = ET.parse(report).getroot()
        suites = [root] if root.tag == "testsuite" else root.findall("testsuite")
        total += sum(int(s.get("tests")) - int(s.get("skipped") or 0) for s in suites)
    return total


def java():
    covered = missed = 0
    reports = []
    for module in MODULES:
        target = Path(module, "target")
        with open(target / "site/jacoco/jacoco.csv", newline="") as f:
            for row in csv.DictReader(f):
                covered += int(row["LINE_COVERED"])
                missed += int(row["LINE_MISSED"])
        reports += sorted((target / "surefire-reports").glob("TEST-*.xml"))
    return {"name": "Java", "covered": covered, "lines": covered + missed, "tests": tests_run(reports)}


def web():
    coverage = Path("web/coverage")
    lines = json.loads((coverage / "coverage-summary.json").read_text())["total"]["lines"]
    reports = sorted(coverage.glob("junit-*.xml"))
    return {"name": "Web", "covered": lines["covered"], "lines": lines["total"], "tests": tests_run(reports)}


def percent(part):
    """Rounded down, so that 100 means every line."""
    if part["lines"] == 0:
        sys.exit("no lines were measured")
    return part["covered"] * 100 // part["lines"]


def badges(out, parts):
    total = {"name": "Total"}
    for key in ("covered", "lines", "tests"):
        total[key] = sum(p[key] for p in parts)
    print("| Part | Lines covered | Tests |\n|---|---|---|")
    for p in [*parts, total]:
        print(f"| {p['name']} | {percent(p)}% ({p['covered']:,} of {p['lines']:,}) | {p['tests']:,} |")
    value = percent(total)
    colour = next(c for least, c in [(90, "brightgreen"), (75, "yellowgreen"), (50, "orange"), (0, "red")] if value >= least)
    out.mkdir(parents=True, exist_ok=True)
    # The format shields.io reads: https://shields.io/badges/endpoint-badge
    for label, message, color in [("coverage", f"{value}%", colour), ("tests", f"{total['tests']:,}", "blue")]:
        badge = {"schemaVersion": 1, "label": label, "message": message, "color": color}
        (out / f"{label}.json").write_text(json.dumps(badge) + "\n")


if __name__ == "__main__":
    match sys.argv[1:]:
        case ["java", out]:
            Path(out).write_text(json.dumps(java()) + "\n")
        case ["web", out]:
            Path(out).write_text(json.dumps(web()) + "\n")
        case ["badges", out, *parts] if parts:
            badges(Path(out), [json.loads(Path(p).read_text()) for p in parts])
        case _:
            sys.exit(__doc__)
