"""Helper script to install WatchAgent IDE skills into Antigravity, Cursor, Claude Code, and Codex."""

from __future__ import annotations

import shutil
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
SKILL_SRC = REPO_ROOT / "skills" / "watchagent-listen"

TARGET_SKILL_DIRS = [
    Path.home() / ".gemini" / "config" / "skills" / "watchagent-listen",
    Path.home() / ".cursor" / "skills" / "watchagent-listen",
    Path.home() / ".claude" / "skills" / "watchagent-listen",
    Path.home() / ".codex" / "skills" / "watchagent-listen",
]


def main() -> None:
    if not SKILL_SRC.exists():
        raise SystemExit(f"Missing skill source: {SKILL_SRC}")

    for dest in TARGET_SKILL_DIRS:
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(SKILL_SRC, dest, dirs_exist_ok=True)
        print(f"Installed skill -> {dest}")


if __name__ == "__main__":
    main()
