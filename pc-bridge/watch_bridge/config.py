"""Configuration loader and runtime settings for WatchAgent PC Bridge."""

from __future__ import annotations

import json
import os
import secrets
from pathlib import Path
from typing import Any

from pydantic import BaseModel, Field

BRIDGE_DIR = Path(__file__).resolve().parent.parent
DEFAULT_CONFIG_PATH = BRIDGE_DIR / "config.json"


class BridgeConfig(BaseModel):
    """Runtime configuration loaded from config.json and environment variables."""

    host: str = Field(default="0.0.0.0")
    port: int = Field(default=8765, ge=1, le=65535)
    discovery_port: int = Field(default=47620, ge=1, le=65535)
    api_token: str = Field(default="")
    default_provider: str = Field(default="antigravity")
    default_mode: str = Field(default="auto")
    ai_digest_enabled: bool = Field(default=True)
    ai_digest_min_chars: int = Field(default=280, ge=80)
    gemini_api_key: str = Field(default="")
    gemini_model: str = Field(default="gemini-2.5-flash")
    workspace_roots: list[str] = Field(default_factory=list)
    handoff_desktop_to_cli: bool = Field(default=True)
    disabled_providers: list[str] = Field(default_factory=list)
    custom_providers: list[dict[str, Any]] = Field(default_factory=list)
    config_path: str = Field(default="", exclude=True)

    def resolved_gemini_api_key(self) -> str:
        """Returns the configured Gemini API key or environment fallback."""
        return (
            self.gemini_api_key.strip()
            or os.environ.get("GEMINI_API_KEY", "").strip()
            or os.environ.get("GOOGLE_API_KEY", "").strip()
        )

    def resolved_workspace_roots(self) -> list[Path]:
        """Returns normalized workspace search roots without hardcoded user paths."""
        roots: list[Path] = []
        for raw in self.workspace_roots:
            expanded = Path(os.path.expanduser(raw)).resolve()
            if expanded.exists() and expanded.is_dir():
                roots.append(expanded)
        default_projects = Path.home() / "Documents" / "My Projects"
        if default_projects.exists() and default_projects.is_dir() and default_projects not in roots:
            roots.append(default_projects)
        return roots


def load_config(config_path: Path | None = None) -> BridgeConfig:
    """Loads configuration from disk, generating a secure token on first run."""
    path = config_path or Path(os.environ.get("WATCHAGENT_CONFIG", str(DEFAULT_CONFIG_PATH)))
    raw_data: dict[str, Any] = {}
    should_write = False

    if path.exists():
        raw_data = json.loads(path.read_text(encoding="utf-8"))
    else:
        should_write = True

    token = str(raw_data.get("api_token") or os.environ.get("WATCHAGENT_API_TOKEN") or "").strip()
    if not token or token == "REPLACE_WITH_SECURE_RANDOM_TOKEN":
        token = secrets.token_urlsafe(32)
        raw_data["api_token"] = token
        should_write = True

    cfg = BridgeConfig(**raw_data)
    cfg.config_path = str(path)

    if env_port := os.environ.get("WATCHAGENT_PORT"):
        cfg.port = int(env_port)
    if env_host := os.environ.get("WATCHAGENT_HOST"):
        cfg.host = env_host

    if should_write:
        save_config(cfg, path)

    return cfg


def save_config(cfg: BridgeConfig, config_path: Path | None = None) -> None:
    """Persists runtime config updates (tokens, custom providers, toggles) cleanly."""
    path = config_path or (Path(cfg.config_path) if cfg.config_path else DEFAULT_CONFIG_PATH)
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(cfg.model_dump(), indent=2) + "\n", encoding="utf-8")
