"""Generic CLI & Codex/Cursor/Grok HarnessProviders for WatchAgent PC Bridge."""

from __future__ import annotations

import asyncio
import json
import logging
import shutil
import subprocess
import sys
import uuid
from dataclasses import dataclass, field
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


def _utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


@dataclass
class _StoredSession:
    info: SessionInfo
    messages: list[MessageTurn] = field(default_factory=list)
    process: asyncio.subprocess.Process | None = None
    task: asyncio.Task[None] | None = None
    cancelled: bool = False


class CustomCliProvider(HarnessProvider):
    """Configurable CLI harness adapter (Codex, Cursor Agent, Grok Build, or custom scripts)."""

    def __init__(
        self,
        config: BridgeConfig,
        provider_id: str,
        display_name: str,
        description: str,
        command: str,
        args_template: list[str] | None = None,
        resume_args_template: list[str] | None = None,
        fallback_commands: list[str] | None = None,
        is_custom: bool = True,
    ) -> None:
        super().__init__()
        self._config = config
        self.provider_id = provider_id
        self.display_name = display_name
        self.description = description
        self._command = command
        self._args_template = args_template or ["-p", "{prompt}"]
        self._resume_args_template = resume_args_template or []
        self._fallback_commands = fallback_commands or []
        self.is_custom = is_custom
        self._store_file = Path.home() / ".watchagent" / "sessions" / f"{provider_id}.json"
        self._sessions: dict[str, _StoredSession] = {}
        self._load_persisted_sessions()

    def _load_persisted_sessions(self) -> None:
        if not self._store_file.exists():
            return
        try:
            raw = json.loads(self._store_file.read_text(encoding="utf-8"))
            for row in raw.get("sessions", []):
                info = SessionInfo(**row["info"])
                if info.status == "running":
                    info.status = "idle"
                msgs = [MessageTurn(**m) for m in row.get("messages", [])]
                self._sessions[info.id] = _StoredSession(info=info, messages=msgs)
        except Exception:
            pass

    def _save_persisted_sessions(self) -> None:
        try:
            self._store_file.parent.mkdir(parents=True, exist_ok=True)
            payload = {
                "sessions": [
                    {
                        "info": st.info.model_dump(),
                        "messages": [m.model_dump() for m in st.messages[-40:]],
                    }
                    for st in list(self._sessions.values())[:30]
                ]
            }
            self._store_file.write_text(json.dumps(payload, indent=2), encoding="utf-8")
        except Exception as exc:
            logger.debug("Failed saving %s sessions: %s", self.provider_id, exc)

    def find_executable(self) -> str | None:
        candidates = [self._command, *self._fallback_commands]
        for cand in candidates:
            if not cand:
                continue
            p = Path(cand)
            if p.is_absolute() and p.exists():
                return str(p)
            if found := shutil.which(cand):
                return found
        return None

    async def get_info(self) -> ProviderInfo:
        exe = self.find_executable()
        return ProviderInfo(
            id=self.provider_id,
            name=self.display_name,
            description=self.description,
            available=bool(exe),
            is_custom=self.is_custom,
            status_detail=f"{Path(exe).name} ready" if exe else f"{self._command} not found",
            capabilities=ProviderCapabilities(
                supports_workspaces=True,
                supports_create=bool(exe),
                supports_followup=bool(exe),
                supports_cancel=bool(exe),
                supports_modes=True,
                modes=["auto", "accept-edits", "plan"],
                models=[],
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
        return workspaces

    async def list_sessions(
        self, workspace_id: str | None = None, limit: int = 20
    ) -> list[SessionInfo]:
        items = [st.info for st in self._sessions.values()]
        if workspace_id:
            items = [s for s in items if not s.workspace_id or s.workspace_id == workspace_id]
        items.sort(key=lambda s: s.updated_at or s.created_at, reverse=True)
        return items[:limit]

    async def get_session(self, session_id: str) -> SessionInfo:
        if st := self._sessions.get(session_id):
            return st.info
        raise KeyError(f"Session not found: {session_id}")

    async def get_messages(
        self, session_id: str, limit: int = 20
    ) -> SessionMessagesResponse:
        if st := self._sessions.get(session_id):
            return SessionMessagesResponse(session=st.info, messages=st.messages[-limit:])
        raise KeyError(f"Session not found: {session_id}")

    async def create_session(
        self,
        prompt: str,
        workspace_id: str | None = None,
        mode: str | None = None,
        model: str | None = None,
        title: str | None = None,
        target: str = "auto",
    ) -> SessionInfo:
        sid = f"{self.provider_id}-{uuid.uuid4().hex[:10]}"
        now = _utc_now_iso()
        ws_name = Path(workspace_id).name if workspace_id and Path(workspace_id).is_dir() else ""
        info = SessionInfo(
            id=sid,
            provider_id=self.provider_id,
            title=title or prompt[:56],
            summary=prompt[:180],
            status="running",
            source="cli",
            workspace_id=workspace_id or "",
            workspace_name=ws_name,
            model=model or "",
            mode=mode or self._config.default_mode or "auto",
            supports_followup=True,
            supports_cancel=True,
            created_at=now,
            updated_at=now,
        )
        stored = _StoredSession(info=info, messages=[])
        self._sessions[sid] = stored
        await self._execute_turn(stored, prompt, is_resume=False)
        return stored.info

    async def send_prompt(
        self,
        session_id: str,
        prompt: str,
        mode: str | None = None,
        model: str | None = None,
        handoff_if_needed: bool = True,
    ) -> SessionInfo:
        stored = self._sessions.get(session_id)
        if stored is None:
            raise KeyError(f"Session not found: {session_id}")
        stored.info.status = "running"
        stored.info.supports_cancel = True
        stored.info.updated_at = _utc_now_iso()
        effective_prompt = prompt
        if not self._resume_args_template and stored.messages:
            recent = "\n".join(f"{m.role.upper()}: {m.text[:800]}" for m in stored.messages[-6:])
            effective_prompt = f"Previous conversation context:\n{recent}\n\nFollow-up request:\n{prompt}"
        await self._execute_turn(stored, effective_prompt, is_resume=bool(self._resume_args_template), display_prompt=prompt)
        return stored.info

    async def cancel_session(self, session_id: str) -> bool:
        stored = self._sessions.get(session_id)
        if stored is None or stored.process is None or stored.info.status != "running":
            return False
        stored.cancelled = True
        stored.info.status = "cancelling"
        stored.info.updated_at = _utc_now_iso()
        try:
            stored.process.terminate()
        except ProcessLookupError:
            pass
        return True

    def _format_args(self, template: list[str], prompt: str, session_id: str, workspace_id: str) -> list[str]:
        return [
            arg.replace("{prompt}", prompt)
            .replace("{session_id}", session_id)
            .replace("{workspace}", workspace_id or ".")
            for arg in template
        ]

    async def _execute_turn(
        self,
        stored: _StoredSession,
        prompt: str,
        is_resume: bool,
        display_prompt: str | None = None,
    ) -> None:
        exe = self.find_executable()
        if not exe:
            raise RuntimeError(f"{self._command} executable not found on this machine")

        template = self._resume_args_template if (is_resume and self._resume_args_template) else self._args_template
        args = self._format_args(template, prompt, stored.info.id, stored.info.workspace_id)
        cmd = [exe, *args]
        cwd = stored.info.workspace_id if stored.info.workspace_id and Path(stored.info.workspace_id).is_dir() else None
        creationflags = subprocess.CREATE_NO_WINDOW if sys.platform == "win32" else 0

        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            cwd=cwd,
            creationflags=creationflags,
        )
        stored.process = proc
        stored.cancelled = False
        stored.messages.append(
            MessageTurn(
                id=f"u-{uuid.uuid4().hex[:8]}",
                role="user",
                text=display_prompt or prompt,
                raw_length=len(display_prompt or prompt),
                created_at=_utc_now_iso(),
            )
        )
        self._save_persisted_sessions()
        await self.emit_event("session.created", {"session": stored.info.model_dump()})
        stored.task = asyncio.create_task(self._monitor_process(stored))

    async def _monitor_process(self, stored: _StoredSession) -> None:
        proc = stored.process
        assert proc is not None and proc.stdout is not None
        chunks: list[str] = []
        try:
            while True:
                line_bytes = await proc.stdout.readline()
                if not line_bytes:
                    break
                line = line_bytes.decode("utf-8", errors="replace").rstrip("\r\n")
                if not line:
                    continue
                # Extract clean text if CLI emits JSON lines, otherwise collect plain stdout.
                delta = line
                if line.startswith("{"):
                    try:
                        obj = json.loads(line)
                        if isinstance(obj.get("response"), str):
                            delta = obj["response"]
                        elif isinstance(obj.get("text"), str):
                            delta = obj["text"]
                        elif isinstance(obj.get("message"), str):
                            delta = obj["message"]
                    except json.JSONDecodeError:
                        pass
                chunks.append(delta)
                stored.info.updated_at = _utc_now_iso()
                await self.emit_event(
                    "session.delta",
                    {"session_id": stored.info.id, "delta": delta},
                )

            rc = await proc.wait()
            stderr_text = (await proc.stderr.read()).decode("utf-8", errors="replace").strip() if proc.stderr else ""
            output_text = "\n".join(chunks).strip() or stderr_text or "(no output)"
            stored.info.updated_at = _utc_now_iso()
            stored.info.supports_cancel = False

            if stored.cancelled:
                stored.info.status = "idle"
                stored.info.summary = "Cancelled"
                await self.emit_event(
                    "session.completed",
                    {"session_id": stored.info.id, "status": "idle", "title": stored.info.title, "summary": "Cancelled"},
                )
            elif rc == 0:
                stored.info.status = "idle"
                stored.info.summary = output_text[:180]
                stored.messages.append(
                    MessageTurn(
                        id=f"a-{uuid.uuid4().hex[:8]}",
                        role="assistant",
                        text=output_text,
                        raw_length=len(output_text),
                        created_at=_utc_now_iso(),
                    )
                )
                await self.emit_event(
                    "session.completed",
                    {
                        "session_id": stored.info.id,
                        "status": "idle",
                        "title": stored.info.title,
                        "summary": output_text[:220],
                    },
                )
            else:
                stored.info.status = "error"
                stored.info.summary = output_text[:180]
                stored.messages.append(
                    MessageTurn(
                        id=f"e-{uuid.uuid4().hex[:8]}",
                        role="assistant",
                        text=f"[Exit {rc}]\n{output_text}",
                        raw_length=len(output_text),
                        created_at=_utc_now_iso(),
                    )
                )
                await self.emit_event(
                    "session.error",
                    {"session_id": stored.info.id, "status": "error", "title": stored.info.title, "error": output_text[:220]},
                )
        except Exception as exc:
            stored.info.status = "error"
            stored.info.supports_cancel = False
            stored.info.summary = str(exc)[:180]
        finally:
            self._save_persisted_sessions()

    async def shutdown(self) -> None:
        for st in list(self._sessions.values()):
            if st.process and st.process.returncode is None:
                try:
                    st.process.terminate()
                except ProcessLookupError:
                    pass
            if st.task and not st.task.done():
                st.task.cancel()


def build_builtin_cli_providers(config: BridgeConfig) -> list[CustomCliProvider]:
    """Creates built-in configurable CLI providers for Codex, Cursor Agent, and Grok."""
    return [
        CustomCliProvider(
            config=config,
            provider_id="codex",
            display_name="Codex CLI",
            description="OpenAI Codex CLI (`codex exec --skip-git-repo-check`)",
            command="codex",
            args_template=["exec", "--skip-git-repo-check", "{prompt}"],
            resume_args_template=["exec", "resume", "--last", "{prompt}"],
            is_custom=False,
        ),
        CustomCliProvider(
            config=config,
            provider_id="cursor",
            display_name="Cursor Agent",
            description="Cursor headless agent CLI (`cursor-agent` / `agent`)",
            command="cursor-agent",
            fallback_commands=["agent"],
            args_template=["-p", "{prompt}", "--output-format", "text"],
            resume_args_template=["--resume", "{session_id}", "-p", "{prompt}"],
            is_custom=False,
        ),
        CustomCliProvider(
            config=config,
            provider_id="grok",
            display_name="Grok Build",
            description="xAI Grok CLI / Grok Build (`grok -p`)",
            command="grok",
            fallback_commands=["grok-cli"],
            args_template=["-p", "{prompt}"],
            is_custom=False,
        ),
    ]
