"""Unit tests for AntigravityProvider parsing and LangGraph WatchDigest."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from watch_bridge.ai_digest import WatchDigestGraph, strip_markdown_for_watch
from watch_bridge.config import BridgeConfig
from watch_bridge.providers.antigravity import (
    AntigravityProvider,
    clean_user_prompt_content,
    parse_transcript_jsonl,
)


def test_clean_user_prompt_extracts_user_request() -> None:
    raw = (
        "<USER_REQUEST>\nFix the Gradle build\n</USER_REQUEST>\n"
        "<ADDITIONAL_METADATA>\nTime: 123\n</ADDITIONAL_METADATA>"
    )
    assert clean_user_prompt_content(raw) == "Fix the Gradle build"

    handoff = (
        "<USER_REQUEST>\nContext from Antigravity Desktop session 'Demo':\n"
        "ASSISTANT: Done\n\nFollow-up request from user:\nRun tests\n</USER_REQUEST>"
    )
    assert clean_user_prompt_content(handoff) == "Run tests"


def test_pending_session_id_alias_resolves() -> None:
    cfg = BridgeConfig(api_token="test-token")
    provider = AntigravityProvider(cfg)
    provider._id_aliases["pending-123"] = "real-uuid-456"
    assert provider.resolve_session_id("pending-123") == "real-uuid-456"
    assert provider.resolve_session_id("real-uuid-456") == "real-uuid-456"


def test_parse_transcript_jsonl_handles_truncation(tmp_path: Path) -> None:
    short_file = tmp_path / "transcript.jsonl"
    full_file = tmp_path / "transcript_full.jsonl"

    short_rows = [
        {
            "step_index": 0,
            "type": "USER_INPUT",
            "created_at": "2026-01-01T10:00:00Z",
            "content": "<USER_REQUEST>\nHello...",
            "truncated_fields": ["content"],
        },
        {
            "step_index": 1,
            "type": "PLANNER_RESPONSE",
            "created_at": "2026-01-01T10:00:05Z",
            "model": "gemini-4-hydrogen-high",
            "content": "**Done!** Fixed `build.gradle`.",
            "tool_calls": [{"name": "edit_file"}],
        },
    ]
    full_rows = [
        {
            "step_index": 0,
            "type": "USER_INPUT",
            "created_at": "2026-01-01T10:00:00Z",
            "content": "<USER_REQUEST>\nHello full prompt\n</USER_REQUEST>",
        },
        short_rows[1],
    ]

    short_file.write_text("\n".join(json.dumps(r) for r in short_rows), encoding="utf-8")
    full_file.write_text("\n".join(json.dumps(r) for r in full_rows), encoding="utf-8")

    turns = parse_transcript_jsonl(short_file, full_file, limit=10)
    assert len(turns) == 2
    assert turns[0].role == "user"
    assert turns[0].text == "Hello full prompt"
    assert turns[1].role == "assistant"
    assert turns[1].tool_count == 1
    assert "Fixed" in turns[1].text


def test_strip_markdown_and_deterministic_langgraph_digest() -> None:
    md = "## Build Failed\n**Error**: Missing `strings.xml` key.\n```bash\n./gradlew test\n```"
    cleaned = strip_markdown_for_watch(md)
    assert "##" not in cleaned
    assert "**" not in cleaned
    assert "[code]" in cleaned

    graph = WatchDigestGraph()
    digest = graph.build_digest(text=md, use_llm=False)
    assert digest.used_llm is False
    assert digest.status_hint == "blocked_error"
    assert len(digest.quick_replies) >= 1


def test_build_agy_command_flags(tmp_path: Path) -> None:
    cfg = BridgeConfig(api_token="test-token", workspace_roots=[str(tmp_path)])
    provider = AntigravityProvider(cfg)
    cmd, cwd = provider._build_agy_command(
        agy_exe="agy",
        prompt="Run tests",
        resume_id="abc-123",
        workspace_id=str(tmp_path),
        mode="auto",
        model="gemini-4-hydrogen-high",
    )
    assert "--conversation" in cmd
    assert "abc-123" in cmd
    assert "--dangerously-skip-permissions" in cmd
    assert "--add-dir" in cmd
    assert cwd == str(tmp_path)
