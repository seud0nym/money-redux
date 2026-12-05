#!/usr/bin/env python3
"""PostToolUse hook: format an edited Java file with Spotless (google-java-format). Fast, no tests.

Runs `mvn -q spotless:apply` limited to the one file that was edited, so the edit and the format check in CI agree.
Other file types are ignored. A formatting failure (for example a syntax error in the file) is shown, not fatal.
"""
import json
import os
import re
import subprocess
import sys
from pathlib import Path


def spotless_filter(path: Path) -> str:
    """A regex matching exactly this file. Spotless splits the filter on commas, so a literal comma is encoded."""
    return re.escape(str(path)).replace(",", "\\x2c")


def main() -> None:
    try:
        event = json.load(sys.stdin)
    except (ValueError, OSError):
        sys.exit(0)
    path = (event.get("tool_input") or {}).get("file_path")
    if not isinstance(path, str) or not path.endswith(".java"):
        sys.exit(0)
    project = Path(os.environ.get("CLAUDE_PROJECT_DIR") or Path(__file__).resolve().parents[2])
    target = Path(path)
    if not target.is_absolute():
        target = project / target
    if not target.is_file():
        sys.exit(0)
    result = subprocess.run(
        ["mvn", "-q", "-B", "-ntp", "spotless:apply", f"-DspotlessFiles={spotless_filter(target.resolve())}"],
        cwd=project,
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        # Maven's output is about the build, not about user data; show the tail so the failure can be fixed.
        print("spotless:apply failed:\n" + result.stdout[-1500:] + result.stderr[-1500:], file=sys.stderr)
        sys.exit(2)


if __name__ == "__main__":
    main()
