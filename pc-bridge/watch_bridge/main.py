"""FastAPI application and WebSocket hub for WatchAgent PC Bridge."""

from __future__ import annotations

import asyncio
import hmac
import logging
import os
import subprocess
import sys
from contextlib import asynccontextmanager
from typing import Any

from fastapi import Depends, FastAPI, Header, HTTPException, Query, WebSocket, WebSocketDisconnect, status

from watch_bridge import __version__
from watch_bridge.ai_digest import WatchDigestGraph
from watch_bridge.config import BridgeConfig, load_config
from watch_bridge.discovery import UdpDiscoveryService
from watch_bridge.models import (
    CancelResponse,
    CreateSessionRequest,
    DigestRequest,
    ProviderInfo,
    SendPromptRequest,
    SessionInfo,
    SessionMessagesResponse,
    WatchDigest,
    WorkspaceInfo,
)
from watch_bridge.providers import AntigravityProvider, ProviderRegistry

logger = logging.getLogger(__name__)


class WebSocketManager:
    """Broadcasts provider lifecycle events to authenticated phone/watch clients."""

    def __init__(self) -> None:
        self._connections: list[WebSocket] = []

    async def connect(self, websocket: WebSocket) -> None:
        await websocket.accept()
        self._connections.append(websocket)

    def disconnect(self, websocket: WebSocket) -> None:
        if websocket in self._connections:
            self._connections.remove(websocket)

    async def broadcast(self, event: dict[str, Any]) -> None:
        stale: list[WebSocket] = []
        for ws in list(self._connections):
            try:
                await ws.send_json(event)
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
    if not prov_registry.list_ids():
        prov_registry.register(AntigravityProvider(cfg))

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
            "providers": [p.model_dump() for p in await prov_registry.list_info()],
        }

    @app.get("/api/providers", response_model=list[ProviderInfo], dependencies=[Depends(require_bearer)])
    async def list_providers() -> list[ProviderInfo]:
        return await prov_registry.list_info()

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
