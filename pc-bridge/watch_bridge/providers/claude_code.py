"""Claude Code HarnessProvider (claude CLI stream-json + ~/.claude/projects JSONL)."""

from __future__ import annotations

import asyncio
import json
import logging
import os
import shutil
import subprocess
import sys
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from watch_bridge.config import BridgeConfig
from watch_bridge.models import (
    MessageTurn,
    ProviderCapabilities,
    ProviderInfo,
    SessionInfo,
    SessionMessagesResponse,
    WorkspaceInfo,
)
from watch_bridge.providers.base import HarnessProvider

logger = logging.getLogger(__name__)

_MODE_MAP = {
    "auto": "bypassPermissions",
    "accept-edits": "acceptEdits",
    "plan": "plan",
}


@dataclass
class _ClaudeRun:
    session_id: str
    process: asyncio.subprocess.Process | None = None
    task: asyncio.Task[None] | None = None
    status: str = "running"
    title: str = ""
    workspace_id: str = ""
    workspace_name: str = ""
    mode: str = "auto"
    model: str = ""
    prompt: str = ""
    partial_response: str = ""
    created_at: str = ""
    updated_at: str = ""
    cancelled: bool = False
    error_message: str = ""


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def parse_claude_session_jsonl(jsonl_path: Path, limit: int = 20) -> tuple[list[MessageTurn], str]:
    """Parses a Claude Code ~/.claude/projects/*/<uuid>.jsonl transcript."""
    if not jsonl_path.exists():
        return [], ""

    turns: list[MessageTurn] = []
    cwd = ""
    for idx, line in enumerate(jsonl_path.read_text(encoding="utf-8", errors="replace").splitlines()):
        if not line.strip():
            continue
        try:
            entry = json.loads(line)
        except json.JSONDecodeError:
            continue

        if not cwd and entry.get("cwd"):
            cwd = str(entry.get("cwd"))

        etype = entry.get("type")
        if etype not in ("user", "assistant"):
            continue

        msg = entry.get("message") or {}
        content = msg.get("content")
        text_parts: list[str] = []
        tool_count = 0

        if isinstance(content, str):
            text_parts.append(content.strip())
        elif isinstance(content, list):
            for block in content:
                if not isinstance(block, dict):
                    continue
                btype = block.get("type")
                if btype == "text" and block.get("text"):
                    text_parts.append(str(block["text"]).strip())
                elif btype == "tool_use":
                    tool_count += 1
                elif btype == "tool_result":
                    # Skip raw verbose tool results in watch turns
                    continue

        text = "\n".join(p for p in text_parts if p).strip()
        if not text and tool_count == 0:
            continue
        if not text and tool_count > 0:
            text = f"[Tools used: {tool_count}]"

        turns.append(
            MessageTurn(
                id=str(entry.get("uuid") or f"claude-{idx}"),
                role="user" if etype == "user" else "assistant",
                text=text,
                raw_length=len(text),
                created_at=str(entry.get("timestamp") or ""),
                model=str(msg.get("model") or ""),
                tool_count=tool_count,
            )
        )

    if limit > 0 and len(turns) > limit:
        return turns[-limit:], cwd
    return turns, cwd


class ClaudeCodeProvider(HarnessProvider):
    """HarnessProvider backed by Claude Code CLI (`claude -p --output-format stream-json`)."""

    provider_id = "claude"
    display_name = "Claude Code"
    description = "Anthropic Claude Code CLI (stream-json, --resume & ~/.claude/projects)"

    def __init__(self, config: BridgeConfig) -> None:
        super().__init__()
        self._config = config
        self._claude_dir = Path(os.environ.get("CLAUDE_CONFIG_DIR", str(Path.home() / ".claude")))
        self._active_runs: dict[str, _ClaudeRun] = {}
        self._id_aliases: dict[str, str] = {}

    def find_executable(self) -> str | None:
        if found := shutil.which("claude"):
            return found
        if sys.platform == "win32":
            candidate = Path.home() / ".local" / "bin" / "claude.exe"
            if candidate.exists():
                return str(candidate)
        return None

    async def get_info(self) -> ProviderInfo:
        exe = self.find_executable()
        return ProviderInfo(
            id=self.provider_id,
            name=self.display_name,
            description=self.description,
            available=bool(exe),
            status_detail="claude CLI ready" if exe else "claude CLI not installed",
            capabilities=ProviderCapabilities(
                supports_workspaces=True,
                supports_create=bool(exe),
                supports_followup=bool(exe),
                supports_cancel=bool(exe),
                supports_modes=True,
                modes=["auto", "accept-edits", "plan"],
                models=["sonnet", "opus", "haiku"],
            ),
        )

    async def list_workspaces(self) -> list[WorkspaceInfo]:
        workspaces: list[WorkspaceInfo] = []
        seen: set[str] = set()
        for root in self._config.resolved_workspace_roots():
            try:
                for child in sorted(root.iterdir(), key=lambda p: p.name.lower()):
                    if child.is_dir() and not child.name.startswith("."):
                        resolved = str(child.resolve())
                        if resolved not in seen:
                            seen.add(resolved)
                            workspaces.append(
                                WorkspaceInfo(id=resolved, name=child.name, path=resolved, provider_id=self.provider_id)
                            )
            except OSError:
                continue

        projects_dir = self._claude_dir / "projects"
        if projects_dir.exists():
            for jsonl in sorted(projects_dir.rglob("*.jsonl"), key=lambda p: p.stat().st_mtime, reverse=True)[:25]:
                if jsonl.name.startswith("agent-"):
                    continue
                _, cwd = parse_claude_session_jsonl(jsonl, limit=2)
                if cwd and Path(cwd).is_dir():
                    resolved = str(Path(cwd).resolve())
                    if resolved not in seen:
                        seen.add(resolved)
                        workspaces.append(
                            WorkspaceInfo(
                                id=resolved,
                                name=Path(resolved).name,
                                path=resolved,
                                provider_id=self.provider_id,
                            )
                        )
        return workspaces

    def resolve_session_id(self, session_id: str) -> str:
        cur = session_id
        seen: set[str] = set()
        while cur in self._id_aliases and cur not in seen:
            seen.add(cur)
            cur = self._id_aliases[cur]
        return cur

    def _find_session_jsonl(self, session_id: str) -> Path | None:
        projects_dir = self._claude_dir / "projects"
        if not projects_dir.exists():
            return None
        matches = list(projects_dir.rglob(f"{session_id}.jsonl"))
        return matches[0] if matches else None

    async def list_sessions(
        self, workspace_id: str | None = None, limit: int = 20
    ) -> list[SessionInfo]:
        sessions: list[SessionInfo] = []
        seen: set[str] = set()

        for sid, run in self._active_runs.items():
            seen.add(sid)
            sessions.append(
                SessionInfo(
                    id=sid,
                    provider_id=self.provider_id,
                    title=run.title or run.prompt[:56] or sid[:8],
                    summary=(run.partial_response or run.prompt)[:180],
                    status=run.status,  # type: ignore[arg-type]
                    source="cli",
                    workspace_id=run.workspace_id,
                    workspace_name=run.workspace_name,
                    model=run.model,
                    mode=run.mode,
                    supports_followup=True,
                    supports_cancel=run.status == "running",
                    created_at=run.created_at,
                    updated_at=run.updated_at,
                )
            )

        projects_dir = self._claude_dir / "projects"
        if projects_dir.exists():
            files = sorted(
                (p for p in projects_dir.rglob("*.jsonl") if not p.name.startswith("agent-")),
                key=lambda p: p.stat().st_mtime,
                reverse=True,
            )
            for f in files[: limit * 2]:
                sid = f.stem
                if sid in seen:
                    continue
                turns, cwd = parse_claude_session_jsonl(f, limit=4)
                if not turns:
                    continue
                if workspace_id and cwd and str(Path(cwd).resolve()) != str(Path(workspace_id).resolve()):
                    continue
                seen.add(sid)
                first_user = next((t.text for t in turns if t.role == "user"), "")
                last_turn = turns[-1]
                mtime = datetime.fromtimestamp(f.stat().st_mtime, tz=timezone.utc).isoformat().replace("+00:00", "Z")
                sessions.append(
                    SessionInfo(
                        id=sid,
                        provider_id=self.provider_id,
                        title=first_user[:56] or f"Claude {sid[:8]}",
                        summary=last_turn.text[:180],
                        status="idle",
                        source="cli",
                        workspace_id=cwd,
                        workspace_name=Path(cwd).name if cwd else "",
                        model=last_turn.model,
                        mode=self._config.default_mode,
                        supports_followup=True,
                        supports_cancel=False,
                        created_at=turns[0].created_at or mtime,
                        updated_at=last_turn.created_at or mtime,
                    )
                )
                if len(sessions) >= limit:
                    break

        sessions.sort(key=lambda s: s.updated_at or s.created_at, reverse=True)
        return sessions[:limit]

    async def get_session(self, session_id: str) -> SessionInfo:
        session_id = self.resolve_session_id(session_id)
        if run := self._active_runs.get(session_id):
            return SessionInfo(
                id=session_id,
                provider_id=self.provider_id,
                title=run.title or run.prompt[:56] or session_id[:8],
                summary=(run.partial_response or run.prompt)[:180],
                status=run.status,  # type: ignore[arg-type]
                source="cli",
                workspace_id=run.workspace_id,
                workspace_name=run.workspace_name,
                model=run.model,
                mode=run.mode,
                supports_followup=True,
                supports_cancel=run.status == "running",
                created_at=run.created_at,
                updated_at=run.updated_at,
            )

        if f := self._find_session_jsonl(session_id):
            turns, cwd = parse_claude_session_jsonl(f, limit=4)
            first_user = next((t.text for t in turns if t.role == "user"), "")
            last_turn = turns[-1] if turns else None
            mtime = datetime.fromtimestamp(f.stat().st_mtime, tz=timezone.utc).isoformat().replace("+00:00", "Z")
            return SessionInfo(
                id=session_id,
                provider_id=self.provider_id,
                title=first_user[:56] or f"Claude {session_id[:8]}",
                summary=last_turn.text[:180] if last_turn else "",
                status="idle",
                source="cli",
                workspace_id=cwd,
                workspace_name=Path(cwd).name if cwd else "",
                model=last_turn.model if last_turn else "",
                mode=self._config.default_mode,
                supports_followup=True,
                supports_cancel=False,
                created_at=turns[0].created_at if turns else mtime,
                updated_at=(last_turn.created_at if last_turn and last_turn.created_at else mtime),
            )
        raise KeyError(f"Claude session not found: {session_id}")

    async def get_messages(
        self, session_id: str, limit: int = 20
    ) -> SessionMessagesResponse:
        session_id = self.resolve_session_id(session_id)
        session = await self.get_session(session_id)
        turns: list[MessageTurn] = []
        if f := self._find_session_jsonl(session_id):
            turns, _ = parse_claude_session_jsonl(f, limit=limit)
        if run := self._active_runs.get(session_id):
            if run.status == "running":
                if not any(t.role == "user" and t.text == run.prompt for t in turns[-2:]):
                    turns.append(
                        MessageTurn(
                            id="live-user",
                            role="user",
                            text=run.prompt,
                            raw_length=len(run.prompt),
                            created_at=run.created_at,
                        )
                    )
                if run.partial_response:
                    turns.append(
                        MessageTurn(
                            id="live-assistant",
                            role="assistant",
                            text=run.partial_response,
                            raw_length=len(run.partial_response),
                            created_at=run.updated_at,
                            model=run.model,
                        )
                    )
        return SessionMessagesResponse(session=session, messages=turns[-limit:])

    async def create_session(
        self,
        prompt: str,
        workspace_id: str | None = None,
        mode: str | None = None,
        model: str | None = None,
        title: str | None = None,
        target: str = "auto",
    ) -> SessionInfo:
        return await self._spawn_run(
            prompt=prompt,
            resume_id=None,
            workspace_id=workspace_id,
            mode=mode or self._config.default_mode or "auto",
            model=model,
            title=title,
        )

    async def send_prompt(
        self,
        session_id: str,
        prompt: str,
        mode: str | None = None,
        model: str | None = None,
        handoff_if_needed: bool = True,
    ) -> SessionInfo:
        session_id = self.resolve_session_id(session_id)
        session = await self.get_session(session_id)
        return await self._spawn_run(
            prompt=prompt,
            resume_id=session_id,
            workspace_id=session.workspace_id or None,
            mode=mode or session.mode or self._config.default_mode or "auto",
            model=model or session.model or None,
            title=session.title,
        )

    async def cancel_session(self, session_id: str) -> bool:
        session_id = self.resolve_session_id(session_id)
        run = self._active_runs.get(session_id)
        if run is None or run.process is None or run.status != "running":
            return False
        run.cancelled = True
        run.status = "cancelling"
        run.updated_at = _utc_now_iso()
        try:
            run.process.terminate()
        except ProcessLookupError:
            pass
        return True

    def _build_command(
        self,
        exe: str,
        prompt: str,
        session_uuid: str,
        resume_id: str | None,
        workspace_id: str | None,
        mode: str,
        model: str | None,
    ) -> tuple[list[str], str | None]:
        perm_mode = _MODE_MAP.get(mode, "bypassPermissions")
        cmd = [
            exe,
            "-p",
            prompt,
            "--output-format",
            "stream-json",
            "--verbose",
            "--permission-mode",
            perm_mode,
        ]
        if mode == "auto":
            cmd.append("--dangerously-skip-permissions")
        if resume_id:
            cmd.extend(["--resume", resume_id])
        else:
            cmd.extend(["--session-id", session_uuid])
        if model:
            cmd.extend(["--model", model])
        cwd: str | None = None
        if workspace_id and Path(workspace_id).is_dir():
            cwd = workspace_id
            cmd.extend(["--add-dir", workspace_id])
        return cmd, cwd

    async def _spawn_run(
        self,
        prompt: str,
        resume_id: str | None,
        workspace_id: str | None,
        mode: str,
        model: str | None,
        title: str | None,
    ) -> SessionInfo:
        exe = self.find_executable()
        if not exe:
            raise RuntimeError("claude CLI not found on this machine")

        sid = resume_id or str(uuid.uuid4())
        cmd, cwd = self._build_command(exe, prompt, sid, resume_id, workspace_id, mode, model)
        creationflags = subprocess.CREATE_NO_WINDOW if sys.platform == "win32" else 0
        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            cwd=cwd,
            creationflags=creationflags,
        )

        now = _utc_now_iso()
        ws_name = Path(workspace_id).name if workspace_id and Path(workspace_id).is_dir() else ""
        run = _ClaudeRun(
            session_id=sid,
            process=proc,
            status="running",
            title=title or prompt[:56],
            workspace_id=workspace_id or "",
            workspace_name=ws_name,
            mode=mode,
            model=model or "",
            prompt=prompt,
            created_at=now,
            updated_at=now,
        )
        self._active_runs[sid] = run
        run.task = asyncio.create_task(self._monitor_run(run))

        info = SessionInfo(
            id=sid,
            provider_id=self.provider_id,
            title=run.title,
            summary=prompt[:180],
            status="running",
            source="cli",
            workspace_id=run.workspace_id,
            workspace_name=run.workspace_name,
            model=run.model,
            mode=run.mode,
            supports_followup=True,
            supports_cancel=True,
            created_at=now,
            updated_at=now,
        )
        await self.emit_event("session.created", {"session": info.model_dump()})
        return info

    async def _monitor_run(self, run: _ClaudeRun) -> None:
        proc = run.process
        assert proc is not None and proc.stdout is not None
        try:
            while True:
                raw_line = await proc.stdout.readline()
                if not raw_line:
                    break
                line = raw_line.decode("utf-8", errors="replace").strip()
                if not line:
                    continue
                try:
                    ev = json.loads(line)
                except json.JSONDecodeError:
                    continue

                if ev_sid := ev.get("session_id"):
                    real_sid = str(ev_sid)
                    if real_sid != run.session_id:
                        old = run.session_id
                        self._active_runs.pop(old, None)
                        run.session_id = real_sid
                        self._active_runs[real_sid] = run
                        self._id_aliases[old] = real_sid

                etype = ev.get("type")
                if etype == "assistant":
                    msg = ev.get("message") or {}
                    content = msg.get("content")
                    if isinstance(content, list):
                        chunk = "\n".join(
                            str(b.get("text", ""))
                            for b in content
                            if isinstance(b, dict) and b.get("type") == "text" and b.get("text")
                        ).strip()
                        if chunk:
                            run.partial_response = chunk
                            run.updated_at = _utc_now_iso()
                            await self.emit_event(
                                "session.delta",
                                {"session_id": run.session_id, "delta": chunk},
                            )
                elif etype == "result" and ev.get("result"):
                    run.partial_response = str(ev["result"]).strip()

            rc = await proc.wait()
            stderr_text = (await proc.stderr.read()).decode("utf-8", errors="replace").strip() if proc.stderr else ""
            run.updated_at = _utc_now_iso()
            if run.cancelled:
                run.status = "idle"
                await self.emit_event(
                    "session.completed",
                    {"session_id": run.session_id, "status": "idle", "title": run.title, "summary": "Cancelled"},
                )
            elif rc == 0:
                run.status = "idle"
                await self.emit_event(
                    "session.completed",
                    {
                        "session_id": run.session_id,
                        "status": "idle",
                        "title": run.title,
                        "summary": (run.partial_response or "Completed")[:220],
                    },
                )
            else:
                run.status = "error"
                run.error_message = stderr_text or f"claude exited with code {rc}"
                await self.emit_event(
                    "session.error",
                    {"session_id": run.session_id, "status": "error", "title": run.title, "error": run.error_message[:220]},
                )
        except Exception as exc:
            run.status = "error"
            run.error_message = str(exc)
            await self.emit_event(
                "session.error",
                {"session_id": run.session_id, "status": "error", "title": run.title, "error": str(exc)[:220]},
            )

    async def shutdown(self) -> None:
        for run in list(self._active_runs.values()):
            if run.process and run.process.returncode is None:
                try:
                    run.process.terminate()
                except ProcessLookupError:
                    pass
            if run.task and not run.task.done():
                run.task.cancel()
