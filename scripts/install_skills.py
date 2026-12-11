"""Install WatchAgent listener skill and lightweight passive rule across IDEs."""

from __future__ import annotations

import shutil
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
SKILL_SRC = REPO_ROOT / "skills" / "watchagent-listen"
RULE_SRC = REPO_ROOT / "rules" / "watchagent-sync.md"

TARGET_SKILL_DIRS = [
    Path.home() / ".gemini" / "config" / "skills" / "watchagent-listen",
    Path.home() / ".cursor" / "skills" / "watchagent-listen",
    Path.home() / ".claude" / "skills" / "watchagent-listen",
    Path.home() / ".codex" / "skills" / "watchagent-listen",
]


def install_skills() -> None:
    if not SKILL_SRC.exists():
        raise SystemExit(f"Missing skill source: {SKILL_SRC}")
    for dest in TARGET_SKILL_DIRS:
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copytree(SKILL_SRC, dest, dirs_exist_ok=True)
        print(f"Installed skill -> {dest}")


def install_rules() -> None:
    if not RULE_SRC.exists():
        raise SystemExit(f"Missing rule source: {RULE_SRC}")
    rule_text = RULE_SRC.read_text(encoding="utf-8")

    # Antigravity & Claude Code Markdown rules
    md_targets = [
        Path.home() / ".gemini" / "config" / "rules" / "watchagent_sync.md",
        Path.home() / ".claude" / "rules" / "watchagent-sync.md",
    ]
    for dest in md_targets:
        dest.parent.mkdir(parents=True, exist_ok=True)
        dest.write_text(rule_text, encoding="utf-8")
        print(f"Installed rule  -> {dest}")

    # Cursor .mdc rule format
    cursor_rule = Path.home() / ".cursor" / "rules" / "watchagent-sync.mdc"
    cursor_rule.parent.mkdir(parents=True, exist_ok=True)
    mdc_content = (
        "---\n"
        "description: Passive WatchAgent watch/phone context sync (on-demand, no auto-polling)\n"
        "alwaysApply: true\n"
        "---\n\n"
        + rule_text
    )
    cursor_rule.write_text(mdc_content, encoding="utf-8")
    print(f"Installed rule  -> {cursor_rule}")


def main() -> None:
    install_skills()
    install_rules()


if __name__ == "__main__":
    main()
