"""Abstract HarnessProvider interface and dynamic provider registry."""

from __future__ import annotations

from abc import ABC, abstractmethod
from collections.abc import Awaitable, Callable
from typing import Any

from watch_bridge.models import (
    ProviderInfo,
    SessionInfo,
    SessionMessagesResponse,
    WorkspaceInfo,
)

EventCallback = Callable[[dict[str, Any]], Awaitable[None]]


class HarnessProvider(ABC):
    """Base adapter contract that every IDE or AI agent CLI harness implements."""

    provider_id: str
    display_name: str
    description: str

    def __init__(self) -> None:
        self._event_listeners: list[EventCallback] = []

    def add_event_listener(self, callback: EventCallback) -> None:
        if callback not in self._event_listeners:
            self._event_listeners.append(callback)

    async def emit_event(self, event_type: str, payload: dict[str, Any]) -> None:
        event = {"type": event_type, "provider_id": self.provider_id, **payload}
        for listener in list(self._event_listeners):
            try:
                await listener(event)
            except Exception:
                # Listener failures should never break provider execution.
                pass

    @abstractmethod
    async def get_info(self) -> ProviderInfo:
        """Returns availability, metadata, and supported capabilities."""

    @abstractmethod
    async def list_workspaces(self) -> list[WorkspaceInfo]:
        """Lists known workspaces or project directories for this harness."""

    @abstractmethod
    async def list_sessions(
        self, workspace_id: str | None = None, limit: int = 20
    ) -> list[SessionInfo]:
        """Lists recent and active conversations/sessions."""

    @abstractmethod
    async def get_session(self, session_id: str) -> SessionInfo:
        """Fetches metadata and current execution status for a session."""

    @abstractmethod
    async def get_messages(
        self, session_id: str, limit: int = 20
    ) -> SessionMessagesResponse:
        """Returns cleaned conversation turns formatted for small displays."""

    @abstractmethod
    async def create_session(
        self,
        prompt: str,
        workspace_id: str | None = None,
        mode: str | None = None,
        model: str | None = None,
        title: str | None = None,
        target: str = "auto",
    ) -> SessionInfo:
        """Starts a new conversation/session and submits the initial prompt."""

    @abstractmethod
    async def send_prompt(
        self,
        session_id: str,
        prompt: str,
        mode: str | None = None,
        model: str | None = None,
        handoff_if_needed: bool = True,
    ) -> SessionInfo:
        """Sends a follow-up prompt to an existing session."""

    @abstractmethod
    async def cancel_session(self, session_id: str) -> bool:
        """Attempts to cancel an in-progress run; returns True if signalled."""

    async def shutdown(self) -> None:
        """Optional cleanup hook called during FastAPI lifespan shutdown."""
        return None


class ProviderRegistry:
    """Thread-safe registry holding configured HarnessProvider instances."""

    def __init__(self) -> None:
        self._providers: dict[str, HarnessProvider] = {}
        self._disabled: set[str] = set()
        self._listeners: list[EventCallback] = []

    def register(self, provider: HarnessProvider, enabled: bool = True) -> None:
        self._providers[provider.provider_id] = provider
        if enabled:
            self._disabled.discard(provider.provider_id)
        else:
            self._disabled.add(provider.provider_id)
        for listener in self._listeners:
            provider.add_event_listener(listener)

    def unregister(self, provider_id: str) -> bool:
        self._disabled.discard(provider_id)
        return self._providers.pop(provider_id, None) is not None

    def set_enabled(self, provider_id: str, enabled: bool) -> None:
        if provider_id not in self._providers:
            raise KeyError(f"Unknown provider: {provider_id}")
        if enabled:
            self._disabled.discard(provider_id)
        else:
            self._disabled.add(provider_id)

    def is_enabled(self, provider_id: str) -> bool:
        return provider_id not in self._disabled

    def get(self, provider_id: str) -> HarnessProvider:
        if provider_id not in self._providers:
            raise KeyError(f"Unknown provider: {provider_id}")
        return self._providers[provider_id]

    def list_ids(self, include_disabled: bool = False) -> list[str]:
        if include_disabled:
            return list(self._providers.keys())
        return [pid for pid in self._providers if pid not in self._disabled]

    async def list_info(self, include_disabled: bool = False) -> list[ProviderInfo]:
        results: list[ProviderInfo] = []
        for pid, provider in self._providers.items():
            enabled = pid not in self._disabled
            if not include_disabled and not enabled:
                continue
            info = await provider.get_info()
            info.enabled = enabled
            results.append(info)
        return results

    def add_event_listener(self, callback: EventCallback) -> None:
        if callback not in self._listeners:
            self._listeners.append(callback)
        for provider in self._providers.values():
            provider.add_event_listener(callback)

    async def shutdown_all(self) -> None:
        for provider in self._providers.values():
            await provider.shutdown()
