#!/usr/bin/env python3
"""PreToolUse hook: stop Claude Code from reading real financial data.

Blocks (exit code 2, reason on stderr, which Claude sees):
  - Read, Edit, Write, Grep, Glob and NotebookEdit on a sensitive path;
  - Bash commands that name a sensitive path together with a command that would show its contents
    (cat, sqlite3, grep, python, ...). Running the importer on a real file is allowed: its output is
    privacy-safe by design (docs/privacy-and-logging.md).

Sensitive paths: Money files (*.mny, *.mbf), anything under a private/ or data/ directory (outside src/), and, unless
they sit under a synthetic/, samples/, fixtures/ or target/ directory:
  - SQLite databases (*.sqlite, *.db, ...);
  - a book's key file and its copies (*.keys, *.keys.tmp, ...; docs/schema-design.md D18.2);
  - whole books under another name: those a restore keeps (*.replaced-*, *.set-aside-*, *.kept.tmp; D13) and a
    re-key's copy (*.rekey; D18.6).
Put outputs from synthetic sample files under a synthetic/ directory.

This is a guard, not a guarantee: the rules in CLAUDE.md still apply.
"""
import json
import re
import shlex
import sys

MONEY_FILE = re.compile(r"\.(mny|mbf)$", re.IGNORECASE)
DATABASE = re.compile(r"\.(sqlite3?|db)(-wal|-shm|-journal)?$", re.IGNORECASE)
# These two need a name before the dot, and one that is not Object, so that a search of the source for "\.keys" or
# "Object.keys" still runs.
KEY_FILE = re.compile(r"[^/\\](?<!\bObject)\.keys(\.(tmp|new|unused|unsaved)[^/\\]*)?$", re.IGNORECASE)
OTHER_BOOK = re.compile(
    r"[^/\\]\.((replaced|set-aside)-[^/\\]*|(kept\.tmp|rekey)(-wal|-shm|-journal)?)$", re.IGNORECASE)
PRIVATE_DIR = re.compile(r"(^|[/\\])(private|data)([/\\]|$)", re.IGNORECASE)
SOURCE_DIR = re.compile(r"(^|[/\\])src[/\\]")
SAFE_DIR = re.compile(r"(^|[/\\])(synthetic|samples|fixtures|target)([/\\])", re.IGNORECASE)

READERS = {
    "cat", "head", "tail", "less", "more", "strings", "xxd", "od", "hexdump", "sqlite3", "grep", "egrep",
    "fgrep", "rg", "awk", "sed", "jq", "base64", "python", "python3", "py", "node", "perl", "ruby", "sort",
    "uniq", "cut", "diff", "cmp", "tac", "nl", "type", "Get-Content", "gc", "Select-String",
}


def sensitive(path: str) -> bool:
    p = path.strip().strip("'\"")
    if not p:
        return False
    if MONEY_FILE.search(p):
        return True
    if PRIVATE_DIR.search(p) and not SOURCE_DIR.search(p):
        return True
    book = DATABASE.search(p) or KEY_FILE.search(p) or OTHER_BOOK.search(p)
    return bool(book) and not SAFE_DIR.search(p)


def block(reason: str) -> None:
    print(f"Blocked by .claude/hooks/guard_private.py: {reason} "
          "Real financial data must never be read (CLAUDE.md, privacy rules). "
          "Diagnose from structure and counts, or ask the user to run a command and paste non-private output.",
          file=sys.stderr)
    sys.exit(2)


def check_bash(command: str) -> None:
    try:
        tokens = shlex.split(command, posix=True)
    except ValueError:
        tokens = command.split()
    words = [re.split(r"[/\\]", t)[-1] for t in tokens]
    paths = [t for t in tokens if sensitive(t)]
    if paths and any(w in READERS for w in words):
        block("this command would show the contents of a sensitive file.")


def main() -> None:
    try:
        event = json.load(sys.stdin)
    except (ValueError, OSError):
        sys.exit(0)
    tool = event.get("tool_name", "")
    data = event.get("tool_input", {}) or {}
    if tool == "Bash":
        check_bash(str(data.get("command", "")))
        sys.exit(0)
    for key in ("file_path", "path", "notebook_path", "pattern", "glob"):
        value = data.get(key)
        if isinstance(value, str) and sensitive(value):
            block(f"{tool} on a sensitive path.")
    sys.exit(0)


if __name__ == "__main__":
    main()
