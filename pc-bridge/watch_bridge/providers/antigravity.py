"""Hybrid Antigravity HarnessProvider (Desktop ConversationService + agy CLI + transcripts)."""

from __future__ import annotations

import asyncio
import ctypes
import json
import logging
import os
import re
import shutil
import sys
import uuid
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import httpx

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

_DESKTOP_RUN_STATE_MAP = {
    "RUN_STATE_IDLE": "idle",
    "RUN_STATE_RUNNING": "running",
    "RUN_STATE_CANCELLING": "cancelling",
}


@dataclass
class _HubEndpoint:
    http_port: int
    csrf_token: str
    pid: int
    ls_version: str = ""

    @property
    def base_url(self) -> str:
        return f"http://127.0.0.1:{self.http_port}"


@dataclass
class _ActiveCliRun:
    session_id: str
    process: asyncio.subprocess.Process | None = None
    task: asyncio.Task[None] | None = None
    status: str = "running"
    title: str = ""
    workspace_id: str = ""
    workspace_name: str = ""
    parent_session_id: str = ""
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


def _is_pid_alive(pid: int) -> bool:
    if pid <= 0:
        return False
    if sys.platform == "win32":
        PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        STILL_ACTIVE = 259
        kernel32 = ctypes.windll.kernel32
        handle = kernel32.OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, False, pid)
        if not handle:
            return False
        try:
            exit_code = ctypes.c_ulong()
            if kernel32.GetExitCodeProcess(handle, ctypes.byref(exit_code)):
                return exit_code.value == STILL_ACTIVE
            return False
        finally:
            kernel32.CloseHandle(handle)
    try:
        os.kill(pid, 0)
        return True
    except OSError:
        return False


def clean_user_prompt_content(content: str) -> str:
    """Extracts the human prompt from Antigravity XML wrappers in transcript.jsonl."""
    if not content:
        return ""
    match = re.search(r"<USER_REQUEST>\s*(.*?)\s*</USER_REQUEST>", content, flags=re.S)
    text = match.group(1).strip() if match else content
    if not match:
        text = re.sub(r"<ADDITIONAL_METADATA>.*?</ADDITIONAL_METADATA>", "", text, flags=re.S)
        text = re.sub(r"<USER_SETTINGS_CHANGE>.*?</USER_SETTINGS_CHANGE>", "", text, flags=re.S)
    if text.startswith("Context from Antigravity Desktop session "):
        followup_marker = "\n\nFollow-up request from user:\n"
        if followup_marker in text:
            text = text.split(followup_marker, 1)[1]
    return text.strip()


def parse_transcript_jsonl(
    transcript_path: Path,
    full_transcript_path: Path | None = None,
    limit: int = 20,
) -> list[MessageTurn]:
    """Parses Antigravity transcript.jsonl (+ optional transcript_full.jsonl) into clean turns."""
    if not transcript_path.exists():
        return []

    lines = transcript_path.read_text(encoding="utf-8", errors="replace").splitlines()
    full_lines: list[str] | None = None

    turns: list[MessageTurn] = []
    for idx, line in enumerate(lines):
        if not line.strip():
            continue
        try:
            entry = json.loads(line)
        except json.JSONDecodeError:
            continue

        entry_type = entry.get("type", "")
        if entry_type not in ("USER_INPUT", "PLANNER_RESPONSE"):
            continue

        if "content" in (entry.get("truncated_fields") or []) and full_transcript_path and full_transcript_path.exists():
            if full_lines is None:
                full_lines = full_transcript_path.read_text(encoding="utf-8", errors="replace").splitlines()
            if idx < len(full_lines):
                try:
                    full_entry = json.loads(full_lines[idx])
                    entry["content"] = full_entry.get("content", entry.get("content", ""))
                except json.JSONDecodeError:
                    pass

        raw_content = str(entry.get("content") or "")
        if entry_type == "USER_INPUT":
            text = clean_user_prompt_content(raw_content)
            role = "user"
        else:
            text = raw_content.strip()
            role = "assistant"

        tool_calls = entry.get("tool_calls") or []
        if not text and not tool_calls:
            continue
        if not text and tool_calls:
            names = [str(tc.get("name", "tool")) for tc in tool_calls[:4]]
            text = f"[Tools: {', '.join(names)}]"

        turns.append(
            MessageTurn(
                id=f"step-{entry.get('step_index', idx)}",
                role=role,  # type: ignore[arg-type]
                text=text,
                raw_length=len(text),
                created_at=str(entry.get("created_at") or ""),
                model=str(entry.get("model") or ""),
                tool_count=len(tool_calls),
            )
        )

    if limit > 0 and len(turns) > limit:
        return turns[-limit:]
    return turns


class AntigravityProvider(HarnessProvider):
    """Unified provider bridging Antigravity Desktop Language Server and agy CLI."""

    provider_id = "antigravity"
    display_name = "Antigravity"
    description = "Google Antigravity IDE (Desktop monitor/create + agy CLI follow-ups & streaming)"

    def __init__(self, config: BridgeConfig) -> None:
        super().__init__()
        self._config = config
        self._gemini_dir = Path(os.environ.get("ANTIGRAVITY_GEMINI_DIR", str(Path.home() / ".gemini")))
        self._desktop_dir = self._gemini_dir / "antigravity"
        self._cli_dir = self._gemini_dir / "antigravity-cli"
        self._active_runs: dict[str, _ActiveCliRun] = {}
        self._id_aliases: dict[str, str] = {}
        self._cli_sessions_meta: dict[str, SessionInfo] = {}
        self._desktop_poll_tasks: dict[str, asyncio.Task[None]] = {}
        self._cached_models: list[str] = [
            "gemini-4-hydrogen-high",
            "gemini-4-neon-high",
            "gemini-4-carbon-high",
            "claude-sonnet-5-5-high",
            "claude-opus-5-5-high",
        ]

    def find_agy_executable(self) -> str | None:
        if override := os.environ.get("ANTIGRAVITY_CLI_PATH", "").strip():
            if Path(override).exists():
                return override
        if found := shutil.which("agy"):
            return found
        if sys.platform == "win32":
            candidate = Path.home() / "AppData" / "Local" / "agy" / "bin" / "agy.exe"
            if candidate.exists():
                return str(candidate)
        return None

    def discover_desktop_hub(self) -> _HubEndpoint | None:
        env_addr = os.environ.get("ANTIGRAVITY_LS_ADDRESS", "").strip()
        env_csrf = os.environ.get("ANTIGRAVITY_CSRF_TOKEN", "").strip()
        if env_addr and env_csrf and ":" in env_addr:
            try:
                port = int(env_addr.rsplit(":", 1)[1])
                return _HubEndpoint(http_port=port, csrf_token=env_csrf, pid=os.getpid())
            except ValueError:
                pass

        daemon_dir = self._desktop_dir / "daemon"
        if not daemon_dir.exists():
            return None

        candidates = sorted(
            daemon_dir.glob("hub_*.json"),
            key=lambda p: p.stat().st_mtime,
            reverse=True,
        )
        for hub_file in candidates:
            try:
                data = json.loads(hub_file.read_text(encoding="utf-8"))
                pid = int(data.get("pid") or 0)
                port = int(data.get("httpPort") or 0)
                csrf = str(data.get("csrfToken") or "")
                if port > 0 and csrf and _is_pid_alive(pid):
                    return _HubEndpoint(
                        http_port=port,
                        csrf_token=csrf,
                        pid=pid,
                        ls_version=str(data.get("lsVersion") or ""),
                    )
            except Exception:
                continue
        return None

    async def _call_conversation_service(
        self, method: str, payload: dict[str, Any]
    ) -> dict[str, Any] | None:
        hub = self.discover_desktop_hub()
        if hub is None:
            return None
        headers = {
            "Content-Type": "application/json",
            "Connect-Protocol-Version": "1",
            "x-antigravity-csrf-token": hub.csrf_token,
        }
        try:
            async with httpx.AsyncClient(timeout=2.5) as client:
                resp = await client.post(
                    f"{hub.base_url}/product.v1.ConversationService/{method}",
                    headers=headers,
                    json=payload,
                )
                resp.raise_for_status()
                return resp.json()
        except Exception as exc:
            logger.debug("ConversationService.%s unavailable: %s", method, exc)
            return None

    async def get_info(self) -> ProviderInfo:
        agy_path = self.find_agy_executable()
        hub = self.discover_desktop_hub()
        available = bool(agy_path or hub)
        details: list[str] = []
        if hub is not None:
            details.append(f"Desktop LS :{hub.http_port}")
        if agy_path:
            details.append("agy CLI ready")
        if not details:
            details.append("Antigravity not detected")
        return ProviderInfo(
            id=self.provider_id,
            name=self.display_name,
            description=self.description,
            available=available,
            status_detail=" | ".join(details),
            capabilities=ProviderCapabilities(
                supports_workspaces=True,
                supports_create=available,
                supports_followup=bool(agy_path),
                supports_cancel=bool(agy_path),
                supports_modes=True,
                modes=["auto", "accept-edits", "plan"],
                models=self._cached_models,
            ),
        )

    async def list_workspaces(self) -> list[WorkspaceInfo]:
        workspaces: list[WorkspaceInfo] = []
        seen_paths: set[str] = set()

        for root in self._config.resolved_workspace_roots():
            # Include subdirectories that look like projects (git repo or code folder).
            try:
                children = sorted(root.iterdir(), key=lambda p: p.name.lower())
            except OSError:
                continue
            for child in children:
                if not child.is_dir() or child.name.startswith("."):
                    continue
                resolved = str(child.resolve())
                if resolved not in seen_paths:
                    seen_paths.add(resolved)
                    workspaces.append(
                        WorkspaceInfo(
                            id=resolved,
                            name=child.name,
                            path=resolved,
                            provider_id=self.provider_id,
                        )
                    )

        return workspaces

    def _desktop_conv_to_session(self, raw: dict[str, Any]) -> SessionInfo:
        conv_id = str(raw.get("id") or "")
        annotations = raw.get("annotations") or {}
        metadata = raw.get("metadata") or {}
        state = raw.get("state") or {}
        run_state = str(state.get("runState") or "RUN_STATE_IDLE")
        summary = str(state.get("summary") or "").strip()
        title = str(annotations.get("title") or "").strip() or (summary[:60] if summary else conv_id[:8])
        return SessionInfo(
            id=conv_id,
            provider_id=self.provider_id,
            title=title,
            summary=summary[:180],
            status=_DESKTOP_RUN_STATE_MAP.get(run_state, "idle"),  # type: ignore[arg-type]
            source="desktop",
            workspace_id=str(metadata.get("projectId") or ""),
            supports_followup=bool(self.find_agy_executable()) and self._config.handoff_desktop_to_cli,
            supports_cancel=False,
            created_at=str(metadata.get("createTime") or ""),
            updated_at=str(state.get("updateTime") or metadata.get("createTime") or ""),
        )

    def _list_cli_brain_sessions(self, limit: int = 20) -> list[SessionInfo]:
        sessions: list[SessionInfo] = []
        seen: set[str] = set()

        for sid, run in self._active_runs.items():
            seen.add(sid)
            sessions.append(
                SessionInfo(
                    id=sid,
                    provider_id=self.provider_id,
                    title=run.title or (run.prompt[:56] if run.prompt else sid[:8]),
                    summary=(run.partial_response or run.prompt)[:180],
                    status=run.status,  # type: ignore[arg-type]
                    source="cli",
                    workspace_id=run.workspace_id,
                    workspace_name=run.workspace_name,
                    parent_session_id=run.parent_session_id,
                    model=run.model,
                    mode=run.mode,
                    supports_followup=True,
                    supports_cancel=run.status == "running",
                    created_at=run.created_at,
                    updated_at=run.updated_at,
                )
            )

        brain_dir = self._cli_dir / "brain"
        if brain_dir.exists():
            conv_dirs = sorted(
                (p for p in brain_dir.iterdir() if p.is_dir()),
                key=lambda p: p.stat().st_mtime,
                reverse=True,
            )
            for conv_dir in conv_dirs[:limit]:
                sid = conv_dir.name
                if sid in seen:
                    continue
                seen.add(sid)
                transcript = conv_dir / ".system_generated" / "logs" / "transcript.jsonl"
                full_transcript = conv_dir / ".system_generated" / "logs" / "transcript_full.jsonl"
                turns = parse_transcript_jsonl(transcript, full_transcript, limit=4)
                first_user = next((t.text for t in turns if t.role == "user"), "")
                last_turn = turns[-1] if turns else None
                cached_meta = self._cli_sessions_meta.get(sid)
                mtime = datetime.fromtimestamp(conv_dir.stat().st_mtime, tz=timezone.utc).isoformat().replace("+00:00", "Z")
                sessions.append(
                    SessionInfo(
                        id=sid,
                        provider_id=self.provider_id,
                        title=(cached_meta.title if cached_meta else "") or (first_user[:56] if first_user else f"CLI {sid[:8]}"),
                        summary=(last_turn.text[:180] if last_turn else ""),
                        status="idle",
                        source="cli",
                        workspace_id=cached_meta.workspace_id if cached_meta else "",
                        workspace_name=cached_meta.workspace_name if cached_meta else "",
                        model=(last_turn.model if last_turn else "") or (cached_meta.model if cached_meta else ""),
                        mode=cached_meta.mode if cached_meta else self._config.default_mode,
                        supports_followup=True,
                        supports_cancel=False,
                        created_at=turns[0].created_at if turns else mtime,
                        updated_at=(last_turn.created_at if last_turn and last_turn.created_at else mtime),
                    )
                )

        return sessions

    async def list_sessions(
        self, workspace_id: str | None = None, limit: int = 20
    ) -> list[SessionInfo]:
        sessions: list[SessionInfo] = []
        cli_sessions = self._list_cli_brain_sessions(limit=limit)
        sessions.extend(cli_sessions)

        desktop_resp = await self._call_conversation_service(
            "ListConversations",
            {"pageSize": min(max(limit, 1), 50), "includeArchived": False},
        )
        if desktop_resp and isinstance(desktop_resp.get("conversations"), list):
            existing_ids = {s.id for s in sessions}
            for raw in desktop_resp["conversations"]:
                item = self._desktop_conv_to_session(raw)
                if item.id not in existing_ids:
                    sessions.append(item)

        if workspace_id:
            filtered = [s for s in sessions if not s.workspace_id or s.workspace_id == workspace_id]
            sessions = filtered

        sessions.sort(key=lambda s: s.updated_at or s.created_at, reverse=True)
        return sessions[:limit]

    def resolve_session_id(self, session_id: str) -> str:
        seen: set[str] = set()
        cur = session_id
        while cur in self._id_aliases and cur not in seen:
            seen.add(cur)
            cur = self._id_aliases[cur]
        return cur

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
                parent_session_id=run.parent_session_id,
                model=run.model,
                mode=run.mode,
                supports_followup=True,
                supports_cancel=run.status == "running",
                created_at=run.created_at,
                updated_at=run.updated_at,
            )

        desktop_resp = await self._call_conversation_service(
            "GetConversation", {"conversationId": session_id}
        )
        if desktop_resp and isinstance(desktop_resp.get("conversation"), dict):
            return self._desktop_conv_to_session(desktop_resp["conversation"])
        if desktop_resp and desktop_resp.get("id"):
            return self._desktop_conv_to_session(desktop_resp)

        for s in self._list_cli_brain_sessions(limit=50):
            if s.id == session_id:
                return s

        raise KeyError(f"Session not found: {session_id}")

    def _find_transcript_paths(self, session_id: str) -> tuple[Path | None, Path | None]:
        for base in (self._cli_dir, self._desktop_dir):
            logs_dir = base / "brain" / session_id / ".system_generated" / "logs"
            t = logs_dir / "transcript.jsonl"
            tf = logs_dir / "transcript_full.jsonl"
            if t.exists():
                return t, tf
        return None, None

    async def get_messages(
        self, session_id: str, limit: int = 20
    ) -> SessionMessagesResponse:
        session_id = self.resolve_session_id(session_id)
        session = await self.get_session(session_id)
        t_path, tf_path = self._find_transcript_paths(session_id)
        turns: list[MessageTurn] = []
        if t_path is not None:
            turns = parse_transcript_jsonl(t_path, tf_path, limit=limit)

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
        effective_mode = mode or self._config.default_mode or "auto"
        if target == "desktop":
            payload: dict[str, Any] = {"prompt": [{"text": prompt}]}
            if title:
                payload["title"] = title
            if model:
                payload["model"] = model
            if workspace_id and not os.path.sep in workspace_id:
                payload["projectId"] = workspace_id
            created = await self._call_conversation_service("CreateConversation", payload)
            if created and isinstance(created.get("conversation"), dict):
                session = self._desktop_conv_to_session(created["conversation"])
                self._start_desktop_poller(session.id)
                await self.emit_event("session.created", {"session": session.model_dump()})
                return session
            raise RuntimeError("Antigravity Desktop Language Server is not reachable")

        return await self._spawn_cli_run(
            prompt=prompt,
            resume_id=None,
            workspace_id=workspace_id,
            mode=effective_mode,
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
        effective_mode = mode or session.mode or self._config.default_mode or "auto"
        effective_model = model or session.model or None

        if session.source == "desktop":
            if not handoff_if_needed:
                raise RuntimeError("Antigravity Desktop sessions do not support direct follow-up without CLI handoff")
            history = await self.get_messages(session_id, limit=10)
            t_path, tf_path = self._find_transcript_paths(session_id)
            transcript_ref = str(tf_path if (tf_path and tf_path.exists()) else (t_path or ""))
            recent_snippet = "\n".join(
                f"{m.role.upper()}: {m.text[:1200]}" for m in history.messages[-8:]
            )
            transcript_note = (
                f"Full Desktop conversation transcript file (read if you need earlier context): {transcript_ref}\n"
                if transcript_ref
                else ""
            )
            handoff_prompt = (
                f"Context from Antigravity Desktop session '{session.title}' (ID: {session_id}):\n"
                f"{transcript_note}"
                f"{recent_snippet}\n\nFollow-up request from user:\n{prompt}"
                if (recent_snippet or transcript_ref)
                else prompt
            )
            return await self._spawn_cli_run(
                prompt=handoff_prompt,
                resume_id=None,
                workspace_id=session.workspace_id or None,
                parent_session_id=session_id,
                mode=effective_mode,
                model=effective_model,
                title=f"{session.title} (Watch)",
            )

        return await self._spawn_cli_run(
            prompt=prompt,
            resume_id=session_id,
            workspace_id=session.workspace_id or None,
            mode=effective_mode,
            model=effective_model,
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
        await self.emit_event(
            "session.status",
            {"session_id": session_id, "status": "cancelling", "title": run.title},
        )
        try:
            run.process.terminate()
        except ProcessLookupError:
            pass
        return True

    def _build_agy_command(
        self,
        agy_exe: str,
        prompt: str,
        resume_id: str | None,
        workspace_id: str | None,
        mode: str,
        model: str | None,
    ) -> tuple[list[str], str | None]:
        cmd = [agy_exe, "-p", prompt, "--output-format", "stream-json"]
        if resume_id:
            cmd.extend(["--conversation", resume_id])
        if mode in ("auto", "accept-edits", "plan"):
            cmd.extend(["--mode", mode])
        if mode == "auto":
            cmd.append("--dangerously-skip-permissions")
        if model:
            cmd.extend(["--model", model])

        cwd: str | None = None
        if workspace_id and Path(workspace_id).is_dir():
            cwd = workspace_id
            cmd.extend(["--add-dir", workspace_id])
        return cmd, cwd

    async def _spawn_cli_run(
        self,
        prompt: str,
        resume_id: str | None,
        workspace_id: str | None,
        mode: str,
        model: str | None,
        title: str | None,
        parent_session_id: str = "",
    ) -> SessionInfo:
        agy_exe = self.find_agy_executable()
        if not agy_exe:
            raise RuntimeError("agy CLI executable not found on this machine")

        cmd, cwd = self._build_agy_command(
            agy_exe=agy_exe,
            prompt=prompt,
            resume_id=resume_id,
            workspace_id=workspace_id,
            mode=mode,
            model=model,
        )

        creationflags = 0
        if sys.platform == "win32":
            creationflags = getattr(subprocess_flags := __import__("subprocess"), "CREATE_NO_WINDOW", 0)

        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            cwd=cwd,
            creationflags=creationflags,
        )

        now = _utc_now_iso()
        temp_id = resume_id or f"pending-{uuid.uuid4().hex[:12]}"
        ws_name = Path(workspace_id).name if workspace_id and Path(workspace_id).exists() else ""
        run = _ActiveCliRun(
            session_id=temp_id,
            process=proc,
            status="running",
            title=title or prompt[:56],
            workspace_id=workspace_id or "",
            workspace_name=ws_name,
            parent_session_id=parent_session_id,
            mode=mode,
            model=model or "",
            prompt=prompt,
            created_at=now,
            updated_at=now,
        )
        self._active_runs[temp_id] = run

        init_ready = asyncio.Event()
        run.task = asyncio.create_task(self._monitor_cli_process(run, init_ready))

        if not resume_id:
            try:
                await asyncio.wait_for(init_ready.wait(), timeout=1.0)
            except asyncio.TimeoutError:
                pass

        info = SessionInfo(
            id=run.session_id,
            provider_id=self.provider_id,
            title=run.title,
            summary=run.prompt[:180],
            status=run.status,  # type: ignore[arg-type]
            source="cli",
            workspace_id=run.workspace_id,
            workspace_name=run.workspace_name,
            parent_session_id=run.parent_session_id,
            model=run.model,
            mode=run.mode,
            supports_followup=True,
            supports_cancel=run.status == "running",
            created_at=run.created_at,
            updated_at=run.updated_at,
        )
        self._cli_sessions_meta[run.session_id] = info
        await self.emit_event("session.created", {"session": info.model_dump()})
        return info

    async def _monitor_cli_process(self, run: _ActiveCliRun, init_ready: asyncio.Event) -> None:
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
                    event = json.loads(line)
                except json.JSONDecodeError:
                    continue

                ev_type = event.get("event")
                real_id = event.get("conversation_id")
                if real_id and real_id != run.session_id:
                    old_id = run.session_id
                    self._active_runs.pop(old_id, None)
                    run.session_id = str(real_id)
                    self._active_runs[run.session_id] = run
                    self._id_aliases[old_id] = run.session_id
                    if old_meta := self._cli_sessions_meta.pop(old_id, None):
                        old_meta.id = run.session_id
                        self._cli_sessions_meta[run.session_id] = old_meta
                if ev_type == "init":
                    init_ready.set()
                elif ev_type == "step_update":
                    su = event.get("step_update") or {}
                    if delta := su.get("text_delta"):
                        run.partial_response += str(delta)
                        run.updated_at = _utc_now_iso()
                        await self.emit_event(
                            "session.delta",
                            {
                                "session_id": run.session_id,
                                "delta": str(delta),
                                "step_type": su.get("step_type", ""),
                            },
                        )
                elif ev_type == "result":
                    res = event.get("result") or {}
                    if resp_text := res.get("response"):
                        run.partial_response = str(resp_text).strip()

            rc = await proc.wait()
            stderr_bytes = await proc.stderr.read() if proc.stderr else b""
            stderr_text = stderr_bytes.decode("utf-8", errors="replace").strip()
            run.updated_at = _utc_now_iso()

            if run.cancelled:
                run.status = "idle"
                await self.emit_event(
                    "session.completed",
                    {
                        "session_id": run.session_id,
                        "status": "idle",
                        "cancelled": True,
                        "title": run.title,
                        "summary": "Cancelled by user",
                    },
                )
            elif rc == 0:
                run.status = "idle"
                await self.emit_event(
                    "session.completed",
                    {
                        "session_id": run.session_id,
                        "parent_session_id": run.parent_session_id,
                        "workspace_id": run.workspace_id,
                        "status": "idle",
                        "cancelled": False,
                        "title": run.title,
                        "summary": (run.partial_response or "Completed")[:220],
                    },
                )
            else:
                run.status = "error"
                run.error_message = stderr_text or f"agy exited with code {rc}"
                await self.emit_event(
                    "session.error",
                    {
                        "session_id": run.session_id,
                        "status": "error",
                        "title": run.title,
                        "error": run.error_message[:220],
                    },
                )
        except Exception as exc:
            run.status = "error"
            run.error_message = str(exc)
            run.updated_at = _utc_now_iso()
            await self.emit_event(
                "session.error",
                {
                    "session_id": run.session_id,
                    "status": "error",
                    "title": run.title,
                    "error": str(exc)[:220],
                },
            )
        finally:
            init_ready.set()

    def _start_desktop_poller(self, session_id: str) -> None:
        if session_id in self._desktop_poll_tasks:
            return
        self._desktop_poll_tasks[session_id] = asyncio.create_task(self._poll_desktop_session(session_id))

    async def _poll_desktop_session(self, session_id: str) -> None:
        try:
            for _ in range(180):  # Up to 6 minutes (2s interval)
                await asyncio.sleep(2.0)
                session = await self.get_session(session_id)
                if session.status != "running":
                    await self.emit_event(
                        "session.completed",
                        {
                            "session_id": session_id,
                            "status": session.status,
                            "title": session.title,
                            "summary": session.summary[:220],
                        },
                    )
                    return
        except Exception:
            pass
        finally:
            self._desktop_poll_tasks.pop(session_id, None)

    async def shutdown(self) -> None:
        for run in list(self._active_runs.values()):
            if run.process and run.process.returncode is None:
                try:
                    run.process.terminate()
                except ProcessLookupError:
                    pass
            if run.task and not run.task.done():
                run.task.cancel()
        for task in list(self._desktop_poll_tasks.values()):
            task.cancel()
        self._desktop_poll_tasks.clear()
