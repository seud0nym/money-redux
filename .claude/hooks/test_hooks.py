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
    # A search of the source for these names runs with the dot escaped. Unescaped, it could be a book's key file.
    ("Grep", {"pattern": "\\.keys", "path": "server/src"}, 0),
    ("Bash", {"command": "grep -rn 'Object\\.keys' web/src"}, 0),
    ("Bash", {"command": "cat Object.keys"}, 2),
    ("Bash", {"command": "grep -rn '\\.replaced-' server/src"}, 0),
    ("Read", {"file_path": "server/src/main/java/KeyFile.java"}, 0),
    ("Glob", {"pattern": "**/*.keys"}, 2),
    ("Glob", {"pattern": "**/*.replaced-*"}, 2),
]

# A book's files that hold its key or all of its data: blocked, except where synthetic ones are kept.
BOOK = "book.sqlite"
KEPT = [f"{BOOK}.replaced-20260102T030405Z", f"{BOOK}.set-aside-20260102T030405Z", f"{BOOK}.kept.tmp",
        f"{BOOK}.rekey"]
BOOK_FILES = [f"{BOOK}-journal"]
BOOK_FILES += [f"{BOOK}.keys{end}" for end in ("", ".tmp", ".new", ".unused", ".unused.2", ".unsaved")]
BOOK_FILES += [f"{KEPT[0]}.keys", f"{KEPT[1]}.keys"]
BOOK_FILES += [kept + end for kept in KEPT for end in ("", "-wal", "-shm", "-journal")]
for name in BOOK_FILES:
    CASES += [
        ("Read", {"file_path": f"/home/u/MoneyRedux/{name}"}, 2),
        ("Read", {"file_path": f"C:\\Users\\u\\MoneyRedux\\{name}"}, 2),
        ("Bash", {"command": f"strings /home/u/MoneyRedux/{name}"}, 2),
        ("Read", {"file_path": f"scratch/synthetic/{name}"}, 0),
        ("Bash", {"command": f"strings scratch/synthetic/{name}"}, 0),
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
