"""FastAPI application and WebSocket hub for WatchAgent PC Bridge."""

from __future__ import annotations

import asyncio
import hmac
import logging
import os
import subprocess
import sys
from collections import deque
from contextlib import asynccontextmanager
from datetime import datetime, timezone
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Query, WebSocket, WebSocketDisconnect, status

from watch_bridge import __version__
from watch_bridge.ai_digest import WatchDigestGraph
from watch_bridge.config import BridgeConfig, load_config, save_config
from watch_bridge.discovery import UdpDiscoveryService
from watch_bridge.models import (
    CancelResponse,
    CreateSessionRequest,
    CustomProviderSpec,
    DigestRequest,
    ProviderInfo,
    ProviderToggleRequest,
    SendPromptRequest,
    SessionInfo,
    SessionMessagesResponse,
    WatchDigest,
    WorkspaceInfo,
)
from watch_bridge.providers import (
    AntigravityProvider,
    ClaudeCodeProvider,
    CustomCliProvider,
    ProviderRegistry,
    build_builtin_cli_providers,
)

logger = logging.getLogger(__name__)


class WebSocketManager:
    """Broadcasts provider lifecycle events to authenticated phone/watch clients and keeps a recent buffer."""

    def __init__(self, maxlen: int = 200) -> None:
        self._connections: list[WebSocket] = []
        self._history: deque[dict[str, Any]] = deque(maxlen=maxlen)
        self._seq: int = 0
        self._event_notify = asyncio.Condition()

    async def connect(self, websocket: WebSocket) -> None:
        await websocket.accept()
        self._connections.append(websocket)

    def disconnect(self, websocket: WebSocket) -> None:
        if websocket in self._connections:
            self._connections.remove(websocket)

    def _matches_filter(
        self,
        ev: dict[str, Any],
        since: int,
        workspace_id: str | None = None,
        parent_session_id: str | None = None,
    ) -> bool:
        if int(ev.get("seq", 0)) <= since:
            return False
        sess = ev.get("session") if isinstance(ev.get("session"), dict) else {}
        ev_ws = str(ev.get("workspace_id") or sess.get("workspace_id") or "")
        ev_parent = str(ev.get("parent_session_id") or sess.get("parent_session_id") or "")
        if parent_session_id and ev_parent != parent_session_id:
            return False
        if workspace_id and ev_ws.lower() != workspace_id.lower():
            return False
        return True

    def recent_events(
        self,
        since: int = 0,
        limit: int = 50,
        workspace_id: str | None = None,
        parent_session_id: str | None = None,
    ) -> tuple[int, list[dict[str, Any]]]:
        items = [
            ev
            for ev in self._history
            if self._matches_filter(ev, since, workspace_id=workspace_id, parent_session_id=parent_session_id)
        ]
        if limit > 0 and len(items) > limit:
            items = items[-limit:]
        return self._seq, items

    async def wait_for_events(
        self,
        since: int = 0,
        timeout: float = 20.0,
        limit: int = 50,
        workspace_id: str | None = None,
        parent_session_id: str | None = None,
    ) -> tuple[int, list[dict[str, Any]]]:
        latest, items = self.recent_events(
            since=since, limit=limit, workspace_id=workspace_id, parent_session_id=parent_session_id
        )
        if items:
            return latest, items
        deadline = asyncio.get_running_loop().time() + max(0.5, min(timeout, 60.0))
        while True:
            remaining = deadline - asyncio.get_running_loop().time()
            if remaining <= 0:
                break
            cur_seq = self._seq
            async with self._event_notify:
                try:
                    await asyncio.wait_for(
                        self._event_notify.wait_for(lambda: self._seq > cur_seq),
                        timeout=remaining,
                    )
                except asyncio.TimeoutError:
                    break
            latest, items = self.recent_events(
                since=since, limit=limit, workspace_id=workspace_id, parent_session_id=parent_session_id
            )
            if items:
                return latest, items
        return self.recent_events(
            since=since, limit=limit, workspace_id=workspace_id, parent_session_id=parent_session_id
        )

    async def broadcast(self, event: dict[str, Any]) -> None:
        self._seq += 1
        enriched = {
            "seq": self._seq,
            "timestamp": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
            **event,
        }
        self._history.append(enriched)
        async with self._event_notify:
            self._event_notify.notify_all()

        stale: list[WebSocket] = []
        for ws in list(self._connections):
            try:
                await ws.send_json(enriched)
            except Exception:
                stale.append(ws)
        for ws in stale:
            self.disconnect(ws)


def create_app(
    config: BridgeConfig | None = None,
    registry: ProviderRegistry | None = None,
    enable_discovery: bool = True,
) -> FastAPI:
    cfg = config or load_config()
    prov_registry = registry or ProviderRegistry()
    if not prov_registry.list_ids(include_disabled=True):
        disabled = set(cfg.disabled_providers)
        prov_registry.register(AntigravityProvider(cfg), enabled="antigravity" not in disabled)
        prov_registry.register(ClaudeCodeProvider(cfg), enabled="claude" not in disabled)
        for builtin in build_builtin_cli_providers(cfg):
            prov_registry.register(builtin, enabled=builtin.provider_id not in disabled)
        for raw_custom in cfg.custom_providers:
            try:
                spec = CustomProviderSpec(**raw_custom)
                prov_registry.register(
                    CustomCliProvider(
                        config=cfg,
                        provider_id=spec.id,
                        display_name=spec.name,
                        description=spec.description,
                        command=spec.command,
                        args_template=spec.args_template,
                        resume_args_template=spec.resume_args_template,
                        is_custom=True,
                    ),
                    enabled=spec.enabled and spec.id not in disabled,
                )
            except Exception as exc:
                logger.warning("Skipping invalid custom provider %s: %s", raw_custom, exc)

    ws_manager = WebSocketManager()
    digest_graph = WatchDigestGraph()
    discovery_service = (
        UdpDiscoveryService(
            discovery_port=cfg.discovery_port,
            api_port=cfg.port,
            provider_ids_fn=prov_registry.list_ids,
        )
        if enable_discovery
        else None
    )

    prov_registry.add_event_listener(ws_manager.broadcast)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        if discovery_service is not None:
            try:
                await discovery_service.start()
            except OSError as exc:
                logger.warning("UDP discovery disabled (%s)", exc)
        try:
            yield
        finally:
            if discovery_service is not None:
                await discovery_service.stop()
            await prov_registry.shutdown_all()

    app = FastAPI(
        title="WatchAgent PC Bridge",
        version=__version__,
        lifespan=lifespan,
    )
    app.state.config = cfg
    app.state.registry = prov_registry
    app.state.ws_manager = ws_manager

    def _verify_token(token: str) -> None:
        if not hmac.compare_digest(token, cfg.api_token):
            raise HTTPException(
                status_code=status.HTTP_401_UNAUTHORIZED,
                detail="Invalid or missing WatchAgent API token",
            )

    def require_bearer(authorization: str | None = Header(default=None)) -> None:
        if not authorization or not authorization.lower().startswith("bearer "):
            raise HTTPException(
                status_code=status.HTTP_401_UNAUTHORIZED,
                detail="Authorization Bearer token required",
            )
        _verify_token(authorization.split(" ", 1)[1].strip())

    def _resolve_provider(provider_id: str | None = None):
        target_id = provider_id or cfg.default_provider
        try:
            return prov_registry.get(target_id)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.get("/api/health")
    async def health() -> dict[str, Any]:
        return {"ok": True, "service": "watchagent-bridge", "version": __version__}

    def _spawn_restarted_bridge() -> None:
        from watch_bridge.config import BRIDGE_DIR

        flags = 0
        if sys.platform == "win32":
            flags = subprocess.CREATE_NEW_PROCESS_GROUP | subprocess.CREATE_NO_WINDOW
        delay_launcher = (
            "import subprocess, sys, time; "
            "time.sleep(1.2); "
            f"subprocess.Popen([sys.executable, '-m', 'watch_bridge.main'], cwd=sys.argv[1], creationflags={flags})"
        )
        cmd = [sys.executable, "-c", delay_launcher, str(BRIDGE_DIR)]
        kwargs: dict[str, Any] = {"cwd": str(BRIDGE_DIR), "close_fds": True}
        if sys.platform == "win32":
            kwargs["creationflags"] = flags
        else:
            kwargs["start_new_session"] = True
        subprocess.Popen(cmd, **kwargs)

    async def _delayed_restart() -> None:
        await asyncio.sleep(0.3)
        if discovery_service is not None:
            await discovery_service.stop()
        await prov_registry.shutdown_all()
        _spawn_restarted_bridge()
        os._exit(0)

    app.state.schedule_restart = lambda: asyncio.create_task(_delayed_restart())

    @app.get("/api/events", dependencies=[Depends(require_bearer)])
    async def list_recent_events(
        since: int = Query(default=0, ge=0),
        limit: int = Query(default=50, ge=1, le=200),
        workspace_id: str | None = Query(default=None),
        parent_session_id: str | None = Query(default=None),
    ) -> dict[str, Any]:
        latest, events = ws_manager.recent_events(
            since=since, limit=limit, workspace_id=workspace_id, parent_session_id=parent_session_id
        )
        return {"latest_seq": latest, "events": events}

    @app.get("/api/events/wait", dependencies=[Depends(require_bearer)])
    async def wait_events(
        since: int = Query(default=0, ge=0),
        timeout: float = Query(default=20.0, ge=0.5, le=60.0),
        limit: int = Query(default=50, ge=1, le=200),
        workspace_id: str | None = Query(default=None),
        parent_session_id: str | None = Query(default=None),
    ) -> dict[str, Any]:
        latest, events = await ws_manager.wait_for_events(
            since=since,
            timeout=timeout,
            limit=limit,
            workspace_id=workspace_id,
            parent_session_id=parent_session_id,
        )
        return {"latest_seq": latest, "events": events}

    @app.post("/api/server/restart", dependencies=[Depends(require_bearer)])
    async def restart_server() -> dict[str, Any]:
        app.state.schedule_restart()
        return {"ok": True, "restarting": True, "message": "PC Bridge restarting"}

    @app.get("/api/info", dependencies=[Depends(require_bearer)])
    async def bridge_info() -> dict[str, Any]:
        return {
            "service": "watchagent-bridge",
            "version": __version__,
            "default_provider": cfg.default_provider,
            "default_mode": cfg.default_mode,
            "ai_digest_enabled": cfg.ai_digest_enabled,
            "providers": [p.model_dump() for p in await prov_registry.list_info(include_disabled=False)],
            "all_providers": [p.model_dump() for p in await prov_registry.list_info(include_disabled=True)],
        }

    @app.get("/api/providers", response_model=list[ProviderInfo], dependencies=[Depends(require_bearer)])
    async def list_providers(include_disabled: bool = Query(default=False)) -> list[ProviderInfo]:
        return await prov_registry.list_info(include_disabled=include_disabled)

    @app.post("/api/providers/{provider_id}/toggle", response_model=ProviderInfo, dependencies=[Depends(require_bearer)])
    async def toggle_provider(provider_id: str, req: ProviderToggleRequest) -> ProviderInfo:
        try:
            prov_registry.set_enabled(provider_id, req.enabled)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        if req.enabled:
            if provider_id in cfg.disabled_providers:
                cfg.disabled_providers.remove(provider_id)
        else:
            if provider_id not in cfg.disabled_providers:
                cfg.disabled_providers.append(provider_id)
        for item in cfg.custom_providers:
            if item.get("id") == provider_id:
                item["enabled"] = req.enabled
        save_config(cfg)
        info = await prov_registry.get(provider_id).get_info()
        info.enabled = req.enabled
        return info

    @app.post("/api/providers/custom", response_model=ProviderInfo, dependencies=[Depends(require_bearer)])
    async def upsert_custom_provider(spec: CustomProviderSpec) -> ProviderInfo:
        if spec.id in ("antigravity", "claude", "codex", "cursor", "grok"):
            raise HTTPException(status_code=400, detail="Cannot overwrite built-in provider id")
        cfg.custom_providers = [c for c in cfg.custom_providers if c.get("id") != spec.id]
        cfg.custom_providers.append(spec.model_dump())
        if spec.enabled and spec.id in cfg.disabled_providers:
            cfg.disabled_providers.remove(spec.id)
        save_config(cfg)

        adapter = CustomCliProvider(
            config=cfg,
            provider_id=spec.id,
            display_name=spec.name,
            description=spec.description,
            command=spec.command,
            args_template=spec.args_template,
            resume_args_template=spec.resume_args_template,
            is_custom=True,
        )
        prov_registry.register(adapter, enabled=spec.enabled)
        info = await adapter.get_info()
        info.enabled = spec.enabled
        return info

    @app.delete("/api/providers/custom/{provider_id}", dependencies=[Depends(require_bearer)])
    async def delete_custom_provider(provider_id: str) -> dict[str, Any]:
        before = len(cfg.custom_providers)
        cfg.custom_providers = [c for c in cfg.custom_providers if c.get("id") != provider_id]
        if len(cfg.custom_providers) == before:
            raise HTTPException(status_code=404, detail=f"Custom provider not found: {provider_id}")
        if provider_id in cfg.disabled_providers:
            cfg.disabled_providers.remove(provider_id)
        save_config(cfg)
        prov_registry.unregister(provider_id)
        return {"ok": True, "deleted": provider_id}

    @app.get("/api/workspaces", response_model=list[WorkspaceInfo], dependencies=[Depends(require_bearer)])
    async def list_workspaces(provider_id: str | None = Query(default=None)) -> list[WorkspaceInfo]:
        provider = _resolve_provider(provider_id)
        return await provider.list_workspaces()

    @app.get("/api/sessions", response_model=list[SessionInfo], dependencies=[Depends(require_bearer)])
    async def list_sessions(
        provider_id: str | None = Query(default=None),
        workspace_id: str | None = Query(default=None),
        limit: int = Query(default=20, ge=1, le=50),
    ) -> list[SessionInfo]:
        provider = _resolve_provider(provider_id)
        return await provider.list_sessions(workspace_id=workspace_id, limit=limit)

    @app.get("/api/sessions/{session_id}", response_model=SessionInfo, dependencies=[Depends(require_bearer)])
    async def get_session(
        session_id: str,
        provider_id: str | None = Query(default=None),
    ) -> SessionInfo:
        provider = _resolve_provider(provider_id)
        try:
            return await provider.get_session(session_id)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.get(
        "/api/sessions/{session_id}/messages",
        response_model=SessionMessagesResponse,
        dependencies=[Depends(require_bearer)],
    )
    async def get_session_messages(
        session_id: str,
        provider_id: str | None = Query(default=None),
        limit: int = Query(default=20, ge=1, le=50),
        digest: bool = Query(default=True),
    ) -> SessionMessagesResponse:
        provider = _resolve_provider(provider_id)
        try:
            resp = await provider.get_messages(session_id, limit=limit)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

        if digest and resp.messages:
            for turn in reversed(resp.messages):
                if turn.role == "assistant" and turn.text:
                    turn.digest = digest_graph.build_digest(
                        text=turn.text,
                        use_llm=cfg.ai_digest_enabled,
                        min_chars=cfg.ai_digest_min_chars,
                        gemini_api_key=cfg.resolved_gemini_api_key(),
                        gemini_model=cfg.gemini_model,
                    )
                    break
        return resp

    @app.post("/api/sessions", response_model=SessionInfo, dependencies=[Depends(require_bearer)])
    async def create_session(req: CreateSessionRequest) -> SessionInfo:
        provider = _resolve_provider(req.provider_id)
        try:
            return await provider.create_session(
                prompt=req.prompt,
                workspace_id=req.workspace_id,
                mode=req.mode,
                model=req.model,
                title=req.title,
                target=req.target,
            )
        except RuntimeError as exc:
            raise HTTPException(status_code=503, detail=str(exc)) from exc

    @app.post("/api/sessions/{session_id}/prompt", response_model=SessionInfo, dependencies=[Depends(require_bearer)])
    async def send_prompt(
        session_id: str,
        req: SendPromptRequest,
        provider_id: str | None = Query(default=None),
    ) -> SessionInfo:
        provider = _resolve_provider(provider_id)
        handoff = cfg.handoff_desktop_to_cli if req.handoff_if_needed is None else req.handoff_if_needed
        try:
            return await provider.send_prompt(
                session_id=session_id,
                prompt=req.prompt,
                mode=req.mode,
                model=req.model,
                handoff_if_needed=handoff,
            )
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except RuntimeError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc

    @app.post("/api/sessions/{session_id}/cancel", response_model=CancelResponse, dependencies=[Depends(require_bearer)])
    async def cancel_session(
        session_id: str,
        provider_id: str | None = Query(default=None),
    ) -> CancelResponse:
        provider = _resolve_provider(provider_id)
        cancelled = await provider.cancel_session(session_id)
        return CancelResponse(
            session_id=session_id,
            cancelled=cancelled,
            message="Cancellation requested" if cancelled else "Session is not actively running via CLI",
        )

    @app.post("/api/digest", response_model=WatchDigest, dependencies=[Depends(require_bearer)])
    async def build_digest(req: DigestRequest) -> WatchDigest:
        use_llm = cfg.ai_digest_enabled if req.use_llm is None else req.use_llm
        return digest_graph.build_digest(
            text=req.text,
            use_llm=use_llm,
            min_chars=cfg.ai_digest_min_chars,
            gemini_api_key=cfg.resolved_gemini_api_key(),
            gemini_model=cfg.gemini_model,
        )

    @app.websocket("/ws")
    async def websocket_endpoint(websocket: WebSocket, token: str = Query(default="")) -> None:
        auth_header = websocket.headers.get("authorization", "")
        candidate = token
        if not candidate and auth_header.lower().startswith("bearer "):
            candidate = auth_header.split(" ", 1)[1].strip()
        if not candidate or not hmac.compare_digest(candidate, cfg.api_token):
            await websocket.close(code=1008, reason="Unauthorized")
            return

        await ws_manager.connect(websocket)
        try:
            await websocket.send_json({"type": "bridge.connected", "version": __version__})
            while True:
                msg = await websocket.receive_text()
                if msg.strip().lower() == "ping":
                    await websocket.send_json({"type": "pong"})
        except WebSocketDisconnect:
            ws_manager.disconnect(websocket)

    return app


app = create_app()


def main() -> None:
    import os
    import sys
    import uvicorn

    from watch_bridge.config import BRIDGE_DIR

    if sys.stdout is None or sys.stderr is None:
        log_path = BRIDGE_DIR / "bridge.log"
        log_stream = open(log_path, "a", encoding="utf-8", buffering=1)
        if sys.stdout is None:
            sys.stdout = log_stream
        if sys.stderr is None:
            sys.stderr = log_stream

    logging.basicConfig(
        level=logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )
    cfg = load_config()
    uvicorn.run(
        "watch_bridge.main:app",
        host=cfg.host,
        port=cfg.port,
        reload=False,
        log_level="info",
        use_colors=False,
    )


if __name__ == "__main__":
    main()
