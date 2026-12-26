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
  - encrypted backups (*.age);
  - the temporary name a new book is built under (.money-redux-new-book-*.tmp), which can be a second link to the book;
  - a book's key file and its copies (*.keys, *.keys.tmp, ...; docs/schema-design.md D18.2);
  - whole books under another name: those a restore keeps (*.replaced-*, *.set-aside-*, *.kept.tmp; D13) and a
    re-key's copy (*.rekey; D18.6);
  - the list of books, with their names and places, and a server's code for those that nobody may open (books.json,
    books-code.txt; docs/architecture.md, Several books);
  - a server's accounts, with names and password hashes, and the code for the first one (sign-in.json,
    sign-in-code.txt).
A shell wildcard is blocked if it could match one of these: it spells out a dot and fits a book's extension, or
names sqlite, mny, mbf or the temporary name, or fits a file of the list or the sign-in by more than its extension. A bare
"*" or "book*" is not caught, so that searches of the source run.

Put outputs from synthetic sample files under a synthetic/ directory.

This is a guard, not a guarantee: the rules in CLAUDE.md still apply.
"""
import fnmatch
import json
import re
import shlex
import sys

MONEY_FILE = re.compile(r"\.(mny|mbf)$", re.IGNORECASE)
DATABASE = re.compile(r"\.(sqlite3?|db)(-wal|-shm|-journal)?$", re.IGNORECASE)
# These two need a name right before the dot, so that a search of the source still runs with the dot escaped: "\.keys",
# "Object\.keys".
KEY_FILE = re.compile(r"[^/\\]\.keys(\.(tmp|new|unused|unsaved)[^/\\]*)?$", re.IGNORECASE)
OTHER_BOOK = re.compile(
    r"[^/\\]\.((replaced|set-aside)-[^/\\]*|(kept\.tmp|rekey)(-wal|-shm|-journal)?)$", re.IGNORECASE)
BACKUP = re.compile(r"[^/\\]\.age$", re.IGNORECASE)
NEW_BOOK = re.compile(r"\.money-redux-new-book-[^/\\]*\.tmp(-wal|-shm|-journal)?$", re.IGNORECASE)
BOOK_LIST = re.compile(r"(^|[/\\])books(\.json(\.tmp)?|-code\.txt)$", re.IGNORECASE)
SIGN_IN = re.compile(r"(^|[/\\])sign-in(\.json(\.tmp)?|-code\.txt)$", re.IGNORECASE)
# Files guarded by their whole name.
NAMED = (
    "books.json", "books.json.tmp", "books-code.txt", "sign-in.json", "sign-in.json.tmp", "sign-in-code.txt")
# Endings a wildcard is tried against: every guarded one, with the sidecars a database has.
SIDECARS = ("", "-wal", "-shm", "-journal")
# Endings added to a book's name, alone or after its own extension.
ADDED = (
    ".age", ".replaced-1", ".set-aside-1",
    *(ending + end for ending in (".rekey", ".kept.tmp") for end in SIDECARS),
    *(".keys" + end for end in ("", ".tmp", ".new", ".unused", ".unsaved")),
)
SUFFIXES = (
    ".mny", ".mbf", ".sqlite3",
    *(ending + end for ending in (".sqlite", ".db") for end in SIDECARS),
    *(book + added for book in ("", ".sqlite", ".db") for added in ADDED),
)
TEMP_NAMES = tuple(".money-redux-new-book-x.tmp" + end for end in ("", "-wal", "-shm", "-journal"))
WILDCARDS = "*?["
# Stand-ins for wildcard and brace characters that are quoted or escaped, which the shell does not expand.
EXPANDABLE = WILDCARDS + "{},"
STAND_INS = "\x01\x02\x03\x04\x05\x06"
QUOTED = str.maketrans(EXPANDABLE, STAND_INS)
UNQUOTED = str.maketrans(STAND_INS, EXPANDABLE)
# Marks what follows a substitution in the same quoted word. It is checked as part of the whole word instead.
REST = "\x07"
PRIVATE_DIR = re.compile(r"(^|[/\\])(private|data)([/\\]|$)", re.IGNORECASE)
SOURCE_DIR = re.compile(r"(^|[/\\])src[/\\]")
SAFE_DIR = re.compile(r"(^|[/\\])(synthetic|samples|fixtures|target)([/\\])", re.IGNORECASE)

READERS = {
    "cat", "head", "tail", "less", "more", "strings", "xxd", "od", "hexdump", "sqlite3", "grep", "egrep",
    "fgrep", "rg", "awk", "sed", "jq", "base64", "python", "python3", "py", "node", "perl", "ruby", "sort",
    "uniq", "cut", "diff", "cmp", "tac", "nl", "type", "Get-Content", "gc", "Select-String",
}


def in_safe_dir(path: str) -> bool:
    """Whether the path is under a directory for synthetic files. A substitution's own text says nothing about that."""
    found = 1
    while found:
        path, found = re.subn(r"\$\([^()]*\)|`[^`]*`", "X", path)
    # Anything left of a substitution is too nested to read, so it vouches for nothing.
    return "$(" not in path and "`" not in path and bool(SAFE_DIR.search(path))


def sensitive(path: str) -> bool:
    p = path.strip().strip("'\"")
    if not p:
        return False
    if MONEY_FILE.search(p):
        return True
    if PRIVATE_DIR.search(p) and not SOURCE_DIR.search(p):
        return True
    book = any(kind.search(p) for kind in (DATABASE, KEY_FILE, OTHER_BOOK, BACKUP, NEW_BOOK, BOOK_LIST, SIGN_IN))
    return book and not in_safe_dir(p)


def braces(path: str) -> list:
    """The paths that {a,b} alternatives stand for."""
    found = re.search(r"\{([^{}]*,[^{}]*)\}", path)
    if not found:
        return [path]
    head, tail = path[: found.start()], path[found.end():]
    return [p for part in found.group(1).split(",") for p in braces(head + part + tail)]


def wildcard_sensitive(path: str) -> bool:
    """Whether a wildcard in the last part of the path could match a sensitive file."""
    name = re.split(r"[/\\]", path)[-1].lower()
    if not any(c in name for c in WILDCARDS) or in_safe_dir(path):
        return False
    if any(word in name for word in ("sqlite", "mny", "mbf", "money-redux-new-book")):
        return True
    if name.startswith(".") and any(fnmatch.fnmatchcase(temp, name) for temp in TEMP_NAMES):
        return True
    # Not "*.json" or "*.txt", which is every such file of the source.
    if "." in name and name.split(".")[0].strip(WILDCARDS) and any(
            fnmatch.fnmatchcase(own, name) for own in NAMED):
        return True
    # From each dot on, could the pattern be a book's ending, whatever its name?
    return any(
        fnmatch.fnmatchcase(suffix, name[i:]) for i in range(1, len(name)) if name[i] == "." for suffix in SUFFIXES)


def mark_quoted(command: str, substitutions: bool = True) -> str:
    """Replace quoted and escaped wildcard and brace characters with stand-ins.

    A command substitution inside double quotes still runs, so the quotes are closed around it.
    """
    out, quote, escaped = [], "", False
    # The substitutions that interrupted a double-quoted string: what closes each, and its open parentheses.
    inside = []
    i = 0
    while i < len(command):
        c = command[i]
        i += 1
        if escaped:
            out.append(c.translate(QUOTED))
            escaped = False
        elif c == "\\" and quote != "'":
            out.append(c)
            escaped = True
        elif substitutions and quote == '"' and (c == "`" or command.startswith("$(", i - 1)):
            opening = "`" if c == "`" else "$("
            out.append('" ' + opening + " ")
            inside.append(["`" if c == "`" else ")", 0])
            quote = ""
            i += len(opening) - 1
        elif quote:
            out.append(c if c == quote else c.translate(QUOTED))
            quote = "" if c == quote else quote
        elif inside and c == inside[-1][0] and not inside[-1][1]:
            out.append(" " + c + ' "' + REST)
            inside.pop()
            quote = '"'
        else:
            out.append(c)
            if c in "'\"":
                quote = c
            elif inside and inside[-1][0] == ")" and c in "()":
                inside[-1][1] += 1 if c == "(" else -1
    return "".join(out)


def split_command(command: str, substitutions: bool = True) -> list:
    """The command's words, with shell punctuation and backticks split off unless quoted."""
    lexer = shlex.shlex(mark_quoted(command, substitutions), posix=True, punctuation_chars=True)
    lexer.whitespace_split = True
    lexer.commenters = ""
    try:
        tokens = list(lexer)
    except ValueError:
        tokens = re.split(r"[\s();<>|&]+", command)
    words = [t.strip("`") for t in tokens]
    # A quoted word with spaces may be a script for another shell, which expands it.
    return words + [w for t in words if any(c.isspace() for c in t)
                    for w in t.translate(UNQUOTED).split() if "{" in w]


def block(reason: str) -> None:
    print(f"Blocked by .claude/hooks/guard_private.py: {reason} "
          "Real financial data must never be read (CLAUDE.md, privacy rules). "
          "Diagnose from structure and counts, or ask the user to run a command and paste non-private output.",
          file=sys.stderr)
    sys.exit(2)


def check_bash(command: str) -> None:
    # Also as written, so that "$(id -un).keys" keeps its whole name.
    tokens = split_command(command) + split_command(command, substitutions=False)
    words = [re.split(r"[/\\]", t)[-1] for t in tokens]
    paths = [p for t in tokens if not t.startswith(REST) for p in braces(t) if sensitive(p.translate(UNQUOTED)) or wildcard_sensitive(p)]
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
    # Grep reads the contents of the files its glob picks.
    if tool == "Grep" and any(sensitive(g) or wildcard_sensitive(g) for g in braces(str(data.get("glob", "")))):
        block("Grep with a glob that matches sensitive files.")
    sys.exit(0)


if __name__ == "__main__":
    main()
