"""Shared Pydantic models for the harness-agnostic WatchAgent REST & WS API."""

from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, Field

SessionStatus = Literal["idle", "running", "cancelling", "error", "waiting_input"]
MessageRole = Literal["user", "assistant", "system", "tool"]


class ProviderCapabilities(BaseModel):
    supports_workspaces: bool = True
    supports_create: bool = True
    supports_followup: bool = True
    supports_cancel: bool = True
    supports_modes: bool = True
    modes: list[str] = Field(default_factory=lambda: ["auto", "accept-edits", "plan"])
    models: list[str] = Field(default_factory=list)


class ProviderInfo(BaseModel):
    id: str
    name: str
    description: str
    available: bool
    enabled: bool = True
    is_custom: bool = False
    status_detail: str = ""
    capabilities: ProviderCapabilities = Field(default_factory=ProviderCapabilities)


class CustomProviderSpec(BaseModel):
    id: str = Field(min_length=2, max_length=40, pattern=r"^[a-z0-9][a-z0-9_-]*$")
    name: str = Field(min_length=1, max_length=60)
    description: str = Field(default="Custom CLI AI agent harness", max_length=200)
    command: str = Field(min_length=1, max_length=260)
    args_template: list[str] = Field(default_factory=lambda: ["-p", "{prompt}"])
    resume_args_template: list[str] = Field(default_factory=list)
    enabled: bool = True


class ProviderToggleRequest(BaseModel):
    enabled: bool


class WorkspaceInfo(BaseModel):
    id: str
    name: str
    path: str = ""
    provider_id: str


class SessionInfo(BaseModel):
    id: str
    provider_id: str
    title: str
    summary: str = ""
    status: SessionStatus = "idle"
    source: str = "cli"
    workspace_id: str = ""
    workspace_name: str = ""
    parent_session_id: str = ""
    model: str = ""
    mode: str = "auto"
    supports_followup: bool = True
    supports_cancel: bool = True
    created_at: str = ""
    updated_at: str = ""


class WatchDigest(BaseModel):
    """Structured watch-friendly digest of an assistant response."""

    summary: str
    bullets: list[str] = Field(default_factory=list)
    status_hint: Literal["done", "waiting_input", "blocked_error", "needs_approval"] = "done"
    quick_replies: list[str] = Field(default_factory=list)
    used_llm: bool = False


class MessageTurn(BaseModel):
    id: str
    role: MessageRole
    text: str
    raw_length: int = 0
    created_at: str = ""
    model: str = ""
    tool_count: int = 0
    digest: WatchDigest | None = None


class SessionMessagesResponse(BaseModel):
    session: SessionInfo
    messages: list[MessageTurn] = Field(default_factory=list)


class CreateSessionRequest(BaseModel):
    provider_id: str | None = None
    prompt: str = Field(min_length=1, max_length=8000)
    workspace_id: str | None = None
    mode: str | None = None
    model: str | None = None
    title: str | None = None
    target: Literal["auto", "cli", "desktop"] = "auto"


class SendPromptRequest(BaseModel):
    prompt: str = Field(min_length=1, max_length=8000)
    mode: str | None = None
    model: str | None = None
    handoff_if_needed: bool | None = None


class CancelResponse(BaseModel):
    session_id: str
    cancelled: bool
    message: str = ""


class DigestRequest(BaseModel):
    text: str = Field(min_length=1, max_length=32000)
    use_llm: bool | None = None
