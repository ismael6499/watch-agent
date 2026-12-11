# WatchAgent

Control AI coding agents and IDE sessions from your **Wear OS smartwatch**, relayed through your **Android phone** (or over **direct Wi-Fi fallback**) to a harness-agnostic **PC Bridge**.

---

## Architecture

WatchAgent is split into three decoupled modules:

1. **`pc-bridge/` (Python 3.11 · FastAPI · WebSocket · LangGraph)**
   - Exposes a unified REST + WebSocket API (`/api/providers`, `/api/workspaces`, `/api/sessions`, `/api/sessions/{id}/prompt`, `/api/sessions/{id}/cancel`, `/ws`) backed by a pluggable `HarnessProvider` registry.
   - **Built-in & Pluggable Providers (`pc-bridge/watch_bridge/providers/`):**
     - **`AntigravityProvider`:** Discovers running Antigravity Desktop Language Server instances via `~/.gemini/antigravity/daemon/hub_*.json` (`ConversationService`), reads `transcript.jsonl` / `transcript_full.jsonl` turns, executes interactive `agy -p --output-format stream-json --conversation <id>` sessions with cancellation, and hands off Desktop follow-ups with full transcript context.
     - **`ClaudeCodeProvider`:** Reads `~/.claude/projects/**/*.jsonl` sessions and runs `claude -p --output-format stream-json --verbose --resume`.
     - **CLI Harnesses (`codex`, `cursor`, `grok`, and Custom CLIs):** Pre-configured adapters for Codex CLI (`codex`), Cursor Agent (`cursor-agent` / `agent`), and Grok Build (`grok`), plus runtime creation and toggling via `/api/providers/custom` and `/api/providers/{id}/toggle`.
   - **Optional AI Digest (`ai_digest.py` with LangGraph):**
     - A compiled `StateGraph` (`classify_and_clean -> llm_digest | deterministic_digest`) that condenses long code-heavy replies into watch-sized summaries and 1-tap quick-reply chips (using `GEMINI_API_KEY` when enabled, or falling back deterministically with zero API calls).
   - **Security, Multi-PC & Live Event Stream:** Bearer token authentication via git-ignored `config.json`, UDP LAN discovery on port `47620`, `/api/events` + `/api/events/wait` long-polling for IDE listener skills, `POST /api/server/restart`, and silent Windows background launcher (`run_silent.vbs`).

2. **`app/` (Android Phone Companion & Relay · Java 17 · `com.nitsutech.watchagent`)**
   - Bridges **Wear OS Wearable Data Layer** (`MessageClient` + `DataClient`) ↔ **PC Bridge** (`OkHttp` REST + persistent foreground `WebSocket`).
   - **Multi-PC Profiles:** Save and switch between multiple computers (home LAN, office LAN, Tailscale/VPN) with independent hosts, ports, and API tokens, synced automatically to the watch.
   - Full mobile **Chats** tab to browse all desktop & CLI sessions, read responses, send new prompts or follow-ups, and cancel active runs right from your phone.
   - One-tap UDP LAN discovery, provider/mode defaults, quick-prompt preset editor, and synced notification/vibration preferences (temporary mute timers, display duration, vibration patterns, event filters).

3. **`wear/` (Wear OS Watch App · Java 17 · API 30+ · Pure OLED Dark)**
   - Circular-screen native Java UI with rotary bezel scrolling and full `OnBackPressedDispatcher` back-stack navigation.
   - Voice dictation and keyboard compose, synced quick presets, collapsible LangGraph digest cards (`Show Digest` / `Hide Digest`), `AUTO`/`PLAN`/`EDITS` mode toggle, session cancellation, and **direct Wi-Fi fallback** when the phone is out of range.
   - Remote Phone Relay ON/OFF control, bridge ping test, and configurable wrist notifications & haptic patterns directly from the watch or synced from the phone.

---

## Quick Start

### 1. PC Bridge (`pc-bridge/`)

```powershell
cd pc-bridge
py -3.11 -m venv .venv
.\.venv\Scripts\pip.exe install -r requirements.txt
.\.venv\Scripts\python.exe -m watch_bridge.main
```

On first run, `pc-bridge/config.json` (git-ignored) is created automatically with a random `api_token`. Copy `api_token` into the WatchAgent Android companion app after tapping **Auto-Discover PC (LAN)**.

- Optional LLM Watch Digest: set `GEMINI_API_KEY` in your environment or `gemini_api_key` in `pc-bridge/config.json`.
- Silent Windows background start: double-click `pc-bridge/run_silent.vbs`.
- Remote self-restart: `POST http://127.0.0.1:8765/api/server/restart` with `Authorization: Bearer <token>`.
- Install IDE listener skill (`watchagent-listen`) and passive context-sync rule for Antigravity, Cursor, Claude Code, and Codex:
  ```powershell
  python scripts/install_skills.py
  ```

### 2. Android & Wear OS Apps (`:app` and `:wear`)

Both modules must share the same `applicationId` (`com.nitsutech.watchagent`) and signing key so Wearable Data Layer messaging works.

```powershell
.\gradlew :app:assembleDebug :wear:assembleDebug
```

### 3. Tests & Audits

```powershell
# PC Bridge tests
cd pc-bridge && .\.venv\Scripts\python.exe -m pytest tests -v

# Android + Wear unit tests
.\gradlew :app:testDebugUnitTest :wear:testDebugUnitTest

# Layout & i18n parity audit (EN + ES)
node scripts/test-ui-audit.js
```

---

## Adding New Harness Providers

Implement `HarnessProvider` in `pc-bridge/watch_bridge/providers/` and register it in `ProviderRegistry` inside `watch_bridge/main.py`—no changes are required in the Android or Wear OS apps.

---

## License

[MIT](LICENSE)
