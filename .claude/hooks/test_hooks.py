#!/usr/bin/env python3
"""Self-test for the privacy guard hook. Run: python3 -I .claude/hooks/test_hooks.py"""
import json
import subprocess
import sys
from pathlib import Path

HOOK = Path(__file__).resolve().parent / "guard_private.py"

CASES = [
    # (tool, input, expected exit code)
    ("Read", {"file_path": "/home/u/money/Family.mny"}, 2),
    ("Read", {"file_path": "private/report.txt"}, 2),
    ("Read", {"file_path": "C:\\Users\\u\\data\\staging.sqlite"}, 2),
    ("Read", {"file_path": "/home/u/money-private/staging.sqlite"}, 2),
    ("Read", {"file_path": "scratch/synthetic/staging.sqlite"}, 0),
    ("Read", {"file_path": "importer/mny/src/main/java/Main.java"}, 0),
    ("Grep", {"pattern": "TRN", "path": "private"}, 2),
    ("Glob", {"pattern": "**/*.mny"}, 2),
    ("Edit", {"file_path": "docs/privacy-and-logging.md"}, 0),
    ("Read", {"file_path": "web/src/data/accounts.ts"}, 0),
    ("Bash", {"command": "sqlite3 ~/money-private/staging.sqlite 'select * from txn'"}, 2),
    ("Bash", {"command": "cat private/report.txt"}, 2),
    ("Bash", {"command": "strings ~/Family.mny | head"}, 2),
    ("Bash", {"command": "java -jar importer/mny/target/importer-mny.jar extract --money ~/Family.mny --out ~/money-private"}, 0),
    ("Bash", {"command": "mvn -B verify"}, 0),
    ("Bash", {"command": "grep -rn TODO importer"}, 0),
    ("Bash", {"command": "sqlite3 scratch/synthetic/staging.sqlite '.tables'"}, 0),
]


def run(tool: str, data: dict) -> int:
    event = json.dumps({"tool_name": tool, "tool_input": data})
    return subprocess.run([sys.executable, "-I", str(HOOK)], input=event, capture_output=True, text=True).returncode


def main() -> None:
    failures = [(t, d, want, got) for t, d, want in CASES if (got := run(t, d)) != want]
    for t, d, want, got in failures:
        print(f"FAIL {t} {d}: expected exit {want}, got {got}")
    print(f"{len(CASES) - len(failures)}/{len(CASES)} passed")
    sys.exit(1 if failures else 0)


if __name__ == "__main__":
    main()
