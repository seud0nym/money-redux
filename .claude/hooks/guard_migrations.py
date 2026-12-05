#!/usr/bin/env python3
"""PreToolUse hook: Flyway migrations already on main are never edited.

A migration that has reached origin/main may already have run against someone's database, so changing it
would leave their schema out of step. New migrations on a branch can be edited freely until they are merged.
To change a merged migration, add a new one (and ask schema-steward to review it).
"""
import json
import os
import re
import subprocess
import sys

MIGRATION = re.compile(r"[/\\]db[/\\]migration[/\\]V[^/\\]+\.sql$")


def on_main(project_dir: str, path: str) -> bool:
    rel = os.path.relpath(os.path.abspath(path), project_dir).replace(os.sep, "/")
    if rel.startswith(".."):
        return False
    result = subprocess.run(["git", "-C", project_dir, "cat-file", "-e", f"origin/main:{rel}"],
                            capture_output=True)
    return result.returncode == 0


def main() -> None:
    try:
        event = json.load(sys.stdin)
    except (ValueError, OSError):
        sys.exit(0)
    path = str((event.get("tool_input") or {}).get("file_path", ""))
    if not MIGRATION.search(path):
        sys.exit(0)
    project_dir = os.environ.get("CLAUDE_PROJECT_DIR") or event.get("cwd") or os.getcwd()
    if on_main(project_dir, path):
        print("Blocked by .claude/hooks/guard_migrations.py: this Flyway migration is already on main and must "
              "not change. Add a new migration instead, and have schema-steward review it.", file=sys.stderr)
        sys.exit(2)
    sys.exit(0)


if __name__ == "__main__":
    main()
