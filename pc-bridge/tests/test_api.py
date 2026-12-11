"""FastAPI REST and WebSocket integration tests with a mock HarnessProvider."""

from __future__ import annotations

from fastapi.testclient import TestClient

from watch_bridge.config import BridgeConfig
from watch_bridge.main import create_app
from watch_bridge.models import (
    MessageTurn,
    ProviderCapabilities,
    ProviderInfo,
    SessionInfo,
    SessionMessagesResponse,
    WorkspaceInfo,
)
from watch_bridge.providers.base import HarnessProvider, ProviderRegistry


class _StubProvider(HarnessProvider):
    provider_id = "stub"
    display_name = "Stub IDE"
    description = "Stub provider for tests"

    def __init__(self) -> None:
        super().__init__()
        self._sessions: dict[str, SessionInfo] = {
            "s-1": SessionInfo(
                id="s-1",
                provider_id="stub",
                title="Initial session",
                summary="All tests passed",
                status="idle",
                source="cli",
            )
        }

    async def get_info(self) -> ProviderInfo:
        return ProviderInfo(
            id=self.provider_id,
            name=self.display_name,
            description=self.description,
            available=True,
            status_detail="Ready",
            capabilities=ProviderCapabilities(),
        )

    async def list_workspaces(self) -> list[WorkspaceInfo]:
        return [WorkspaceInfo(id="w-1", name="watch-agent", path="/tmp/watch-agent", provider_id="stub")]

    async def list_sessions(self, workspace_id: str | None = None, limit: int = 20) -> list[SessionInfo]:
        return list(self._sessions.values())[:limit]

    async def get_session(self, session_id: str) -> SessionInfo:
        if session_id not in self._sessions:
            raise KeyError("not found")
        return self._sessions[session_id]

    async def get_messages(self, session_id: str, limit: int = 20) -> SessionMessagesResponse:
        return SessionMessagesResponse(
            session=await self.get_session(session_id),
            messages=[
                MessageTurn(id="1", role="user", text="Check status"),
                MessageTurn(id="2", role="assistant", text="**Everything** looks green and tests passed."),
            ],
        )

    async def create_session(self, prompt: str, workspace_id: str | None = None, mode: str | None = None, model: str | None = None, title: str | None = None, target: str = "auto") -> SessionInfo:
        s = SessionInfo(id="s-2", provider_id="stub", title=title or prompt[:20], status="running", mode=mode or "auto")
        self._sessions["s-2"] = s
        await self.emit_event("session.created", {"session": s.model_dump()})
        return s

    async def send_prompt(self, session_id: str, prompt: str, mode: str | None = None, model: str | None = None, handoff_if_needed: bool = True) -> SessionInfo:
        s = await self.get_session(session_id)
        s.status = "running"
        return s

    async def cancel_session(self, session_id: str) -> bool:
        if session_id in self._sessions:
            self._sessions[session_id].status = "idle"
            return True
        return False


def _build_client(tmp_path=None) -> tuple[TestClient, dict[str, str]]:
    cfg = BridgeConfig(
        api_token="secret-test-token",
        default_provider="stub",
        ai_digest_enabled=False,
        config_path=str(tmp_path / "config.json") if tmp_path else "",
    )
    reg = ProviderRegistry()
    reg.register(_StubProvider())
    app = create_app(config=cfg, registry=reg, enable_discovery=False)
    return TestClient(app), {"Authorization": "Bearer secret-test-token"}


def test_health_and_auth() -> None:
    client, headers = _build_client()
    assert client.get("/api/health").status_code == 200
    assert client.get("/api/providers").status_code == 401
    assert client.get("/api/providers", headers=headers).status_code == 200


def test_session_lifecycle_and_digest() -> None:
    client, headers = _build_client()
    workspaces = client.get("/api/workspaces", headers=headers).json()
    assert workspaces[0]["name"] == "watch-agent"

    created = client.post("/api/sessions", headers=headers, json={"prompt": "Run unit tests"}).json()
    assert created["id"] == "s-2"
    assert created["status"] == "running"

    messages = client.get("/api/sessions/s-1/messages", headers=headers).json()
    assert len(messages["messages"]) == 2
    assert messages["messages"][-1]["digest"]["summary"] != ""

    cancelled = client.post("/api/sessions/s-2/cancel", headers=headers).json()
    assert cancelled["cancelled"] is True


def test_websocket_auth_and_ping() -> None:
    client, _ = _build_client()
    with client.websocket_connect("/ws?token=secret-test-token") as ws:
        hello = ws.receive_json()
        assert hello["type"] == "bridge.connected"
        ws.send_text("ping")
        assert ws.receive_json()["type"] == "pong"


def test_server_restart_requires_auth_and_triggers_hook() -> None:
    client, headers = _build_client()
    assert client.post("/api/server/restart").status_code == 401

    called = {"count": 0}
    client.app.state.schedule_restart = lambda: called.__setitem__("count", called["count"] + 1)
    resp = client.post("/api/server/restart", headers=headers)
    assert resp.status_code == 200
    assert resp.json()["restarting"] is True
    assert called["count"] == 1


def test_custom_provider_create_toggle_and_delete(tmp_path) -> None:
    client, headers = _build_client(tmp_path=tmp_path)
    created = client.post(
        "/api/providers/custom",
        headers=headers,
        json={
            "id": "my-agent",
            "name": "My Agent",
            "command": "python",
            "args_template": ["-c", "print('{prompt}')"],
            "enabled": True,
        },
    )
    assert created.status_code == 200
    assert created.json()["id"] == "my-agent"
    assert created.json()["is_custom"] is True

    toggled = client.post("/api/providers/my-agent/toggle", headers=headers, json={"enabled": False})
    assert toggled.status_code == 200
    assert toggled.json()["enabled"] is False

    enabled_list = [p["id"] for p in client.get("/api/providers", headers=headers).json()]
    all_list = [p["id"] for p in client.get("/api/providers?include_disabled=true", headers=headers).json()]
    assert "my-agent" not in enabled_list
    assert "my-agent" in all_list

    deleted = client.delete("/api/providers/custom/my-agent", headers=headers)
    assert deleted.status_code == 200


def test_events_ring_buffer_captures_session_events() -> None:
    client, headers = _build_client()
    created = client.post("/api/sessions", headers=headers, json={"prompt": "Watch event test"})
    assert created.status_code == 200

    ev_resp = client.get("/api/events?since=0&limit=10", headers=headers)
    assert ev_resp.status_code == 200
    payload = ev_resp.json()
    assert payload["latest_seq"] >= 1
    assert any(e["type"] == "session.created" for e in payload["events"])

    wait_resp = client.get("/api/events/wait?since=0&timeout=1&limit=10", headers=headers)
    assert wait_resp.status_code == 200
    assert len(wait_resp.json()["events"]) >= 1

    filtered = client.get("/api/events?since=0&workspace_id=non-existent", headers=headers)
    assert filtered.status_code == 200
    assert filtered.json()["events"] == []
