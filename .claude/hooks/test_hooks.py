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
    # So does a search for the list of books; other JSON files are not guarded.
    ("Bash", {"command": "grep -rn 'books\\.json' server/src"}, 0),
    ("Bash", {"command": "cat /home/u/MoneyRedux/{books,x}.json"}, 2),
    ("Bash", {"command": "cat /home/u/MoneyRedux/book?.json"}, 2),
    ("Bash", {"command": "cat /home/u/MoneyRedux/books.j*"}, 2),
    ("Bash", {"command": "grep -n key web/src/i18n/*.json"}, 0),
    ("Read", {"file_path": "web/src/notebooks.json"}, 0),
    # And for the sign-in files; other text files are not guarded.
    ("Bash", {"command": "grep -rn 'sign-in\\.json' server/src"}, 0),
    ("Bash", {"command": "grep -rn 'sign-in-code\\.txt' server/src"}, 0),
    ("Grep", {"pattern": "sign-in\\.json", "path": "server/src"}, 0),
    ("Bash", {"command": "cat /home/u/MoneyRedux/sign-in.j*"}, 2),
    ("Bash", {"command": "cat /home/u/MoneyRedux/sign?in.json"}, 2),
    ("Bash", {"command": "cat /home/u/MoneyRedux/sign-in*.txt"}, 2),
    ("Bash", {"command": "cat /home/u/MoneyRedux/{sign-in-code,x}.txt"}, 2),
    ("Bash", {"command": "cat /home/u/MoneyRedux/{books-code,x}.txt"}, 2),
    ("Grep", {"pattern": "x", "path": "/home/u/MoneyRedux", "glob": "sign-in*.json"}, 2),
    ("Bash", {"command": "cat docs/*.txt"}, 0),
]

# A book's files that hold its key or all of its data: blocked, except where synthetic ones are kept.
BOOK = "book.sqlite"
KEPT = [f"{BOOK}.replaced-20260102T030405Z", f"{BOOK}.set-aside-20260102T030405Z", f"{BOOK}.kept.tmp",
        f"{BOOK}.rekey"]
BOOK_FILES = [f"{BOOK}-journal"]
BOOK_FILES += [f"{BOOK}.keys{end}" for end in ("", ".tmp", ".new", ".unused", ".unused.2", ".unsaved")]
BOOK_FILES += [f"{KEPT[0]}.keys", f"{KEPT[1]}.keys"]
BOOK_FILES += [kept + end for kept in KEPT for end in ("", "-wal", "-shm", "-journal")]
TEMP = ".money-redux-new-book-01234567-89ab-cdef-0123-456789abcdef.tmp"
BOOK_FILES += [TEMP + end for end in ("", "-wal", "-shm", "-journal")]
# An encrypted backup.
BOOK_FILES += ["money-redux-backup.age"]
# The list of books, and the code for those that nobody may open.
BOOK_FILES += ["books.json", "books.json.tmp", "books-code.txt"]
# The server's accounts, and the code for the first one.
BOOK_FILES += ["sign-in.json", "sign-in.json.tmp", "sign-in-code.txt"]
for name in BOOK_FILES:
    CASES += [
        ("Read", {"file_path": f"/home/u/MoneyRedux/{name}"}, 2),
        ("Read", {"file_path": f"C:\\Users\\u\\MoneyRedux\\{name}"}, 2),
        ("Bash", {"command": f"strings /home/u/MoneyRedux/{name}"}, 2),
        ("Read", {"file_path": f"scratch/synthetic/{name}"}, 0),
        ("Bash", {"command": f"strings scratch/synthetic/{name}"}, 0),
    ]

# Shell punctuation right after a path does not hide it.
for command in ["cat /home/u/b.sqlite; echo", "(strings /home/u/b.sqlite.keys)", "cat /home/u/b.sqlite&&ls",
                "cat /home/u/b.sqlite|head", "cat</home/u/b.sqlite", "echo $(cat /home/u/b.sqlite)",
                "echo `cat /home/u/b.sqlite`", 
                'echo "$(cat /home/u/b.sqlite)"', 'echo "x $(echo $(cat /home/u/b.sqlite)) y"',
                'echo "`cat /home/u/b.sqlite`"', "ls\ncat /home/u/b.sqlite;ls"]:
    CASES.append(("Bash", {"command": command}, 2))

# A shell wildcard that would match a book or its key file.
for pattern in ["b.sqlite*", "*.sqlite*", "b.sq*", "b.*", "*.d?", "b.sqlite.key*", "b.sqlite.keys*", "*sqlite*",
                "Family.mn?", "*Family.*", "Fam?ly.sq*", "Fam*ly.d?", "*ily.k*", "b.{db,bak}", ".money*", ".*", "b.[s]qlite[.]key?", "b.[d]b[.]reke?", "*.rekey*", "*.kept.tmp*", "*.rekey-w?l",
                "b.keys.unuse*", "*.set-aside-*",
                ".money-redux-new-book-*", "*.ag[e]", "b.v2.*"]:
    CASES.append(("Bash", {"command": f"cat /home/u/MoneyRedux/{pattern}"}, 2))
CASES += [
    ("Bash", {"command": "cat scratch/synthetic/b.sqlite*"}, 0),
    ("Bash", {"command": "cat docs/*.md"}, 0),
    ("Bash", {"command": "grep -rn TODO importer/* server/src/*.java"}, 0),
    ("Bash", {"command": "grep -rn 'foo.*' server/src"}, 0),
    ("Bash", {"command": "grep -rn \"import .*sqlite.*\" server/src"}, 0),
    ("Bash", {"command": "grep -rn foo\\.\\* server/src"}, 0),
    ("Bash", {"command": "grep -rn 'a|b; c' server/src | head"}, 0),
    ("Grep", {"pattern": "x", "path": "/home/u/MoneyRedux", "glob": "*.sqlite*"}, 2),
    ("Grep", {"pattern": "x", "path": "web/src", "glob": "*.{ts,tsx}"}, 0),
    ("Grep", {"pattern": "x", "path": "/home/u/MoneyRedux", "glob": "*.{db,txt}"}, 2),
    ("Grep", {"pattern": "x", "path": "/home/u/MoneyRedux", "glob": "*.{age,x}"}, 2),
    ("Bash", {"command": "cat web/tsconfig.*.json web/src/*.{ts,tsx}"}, 0),
    ("Bash", {"command": "grep -rnF 'b.{db,bak}' .claude/hooks"}, 0),
    ("Bash", {"command": "grep -rn b.\\{db,bak\\} .claude/hooks"}, 0),
    ("Bash", {"command": "echo '$(cat /home/u/b.sqlite)'"}, 0),
    ("Bash", {"command": "cat \"/home/u/$(id -un).keys\""}, 2),
    ("Bash", {"command": "bash -c 'cat\t/home/u/b.{sqlite,x}' | head"}, 2),
    ("Bash", {"command": "sqlite3 \"scratch/synthetic/staging-$(date +%s).db\" .tables"}, 0),
    ("Bash", {"command": "cat \"$(pwd)/b.sqlite\""}, 2),
    ("Bash", {"command": "cat \"$(dirname /home/u/synthetic/)/b.sqlite\""}, 2),
    ("Bash", {"command": "cat \"`dirname /home/u/synthetic/`/b.sqlite\""}, 2),
    ("Bash", {"command": "cat \"$(dirname $(echo /home/u/synthetic/))/b.sqlite\""}, 2),
    ("Bash", {"command": "cat \"/home/u/`id -un`.age\""}, 2),
    ("Bash", {"command": "bash -c 'cat /home/u/b.{sqlite,x}' | cat"}, 2),
    ("Bash", {"command": "echo \"`case a in a) :;; esac`\"; cat /home/u/b.* # \""}, 2),
    ("Bash", {"command": "grep -rn \"$(date)\" server/src"}, 0),
    ("Grep", {"pattern": "money-redux-new-book-", "path": "server/src"}, 0),
    ("Bash", {"command": "grep -rn '\\.money-redux-new-book-' server/src"}, 0),
    ("Bash", {"command": "grep -rn '\\.age' server/src"}, 0),
    ("Bash", {"command": "java -jar importer/mny/target/importer-mny.jar extract --money ~/Family.mny --out ~/out; echo"}, 0),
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
