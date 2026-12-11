---
name: watchagent-listen
description: Listen to WatchAgent PC Bridge sessions and live events from a primary IDE chat (Cursor, Antigravity, Claude Code, Codex) so the main conversation can follow prompts and responses triggered from the smartwatch or phone.
---

# WatchAgent Session Listener Skill

Use this skill when the user asks you to monitor, follow, or pull updates from WatchAgent CLI sessions (started from their smartwatch or phone) into this primary IDE chat.

## 1. How It Knows Which Session to Listen To

Match incoming WatchAgent sessions and events using three priority signals:

1. **Exact `session_id`**: If the user names a specific session ID, poll that session directly.
2. **`parent_session_id` (Desktop → CLI handoff)**: In Antigravity, check `ANTIGRAVITY_CONVERSATION_ID` in the shell environment and pass `parent_session_id=$ANTIGRAVITY_CONVERSATION_ID` to `/api/events` or `/api/events/wait`. Watch replies spawned from this Desktop chat carry its ID as `parent_session_id`.
3. **`workspace_id` (Cursor / Claude Code / Codex / Repo match)**: Pass `workspace_id=<current_workspace_abs_path>` (URL-encoded) to `/api/events`, `/api/events/wait`, or `/api/sessions` to follow only watch/phone activity inside the current repository.

## 2. Local Bridge Discovery & Auth

WatchAgent `pc-bridge` runs on `http://127.0.0.1:8765` (or custom port in `pc-bridge/config.json`) and stores its local API token in `pc-bridge/config.json` (`api_token`). Never hardcode tokens.

```python
import json, os, urllib.parse, urllib.request
from pathlib import Path

cfg_path = Path("pc-bridge/config.json")
cfg = json.loads(cfg_path.read_text(encoding="utf-8"))
base = f"http://127.0.0.1:{cfg['port']}"
headers = {"Authorization": f"Bearer {cfg['api_token']}"}

params = {"limit": "10"}
if conv_id := os.environ.get("ANTIGRAVITY_CONVERSATION_ID"):
    params["parent_session_id"] = conv_id
else:
    params["workspace_id"] = str(Path.cwd().resolve())

qs = urllib.parse.urlencode(params)
req = urllib.request.Request(f"{base}/api/events?{qs}", headers=headers)
with urllib.request.urlopen(req, timeout=25) as r:
    print(r.read().decode("utf-8"))
```

If this workspace is not `watch-agent`, read `WATCHAGENT_CONFIG` or set `WATCHAGENT_BRIDGE_URL` and `WATCHAGENT_API_TOKEN`.

## 3. Long-Polling Live Updates (`/api/events/wait`)

1. Read `latest_seq` from `GET /api/events?limit=1`.
2. Call `GET /api/events/wait?since=<latest_seq>&timeout=25&parent_session_id=...` (or `workspace_id=...`).
3. When `session.completed`, `session.error`, or `session.created` arrives, read the turns via:
   `GET /api/sessions/<session_id>/messages?provider_id=<provider_id>&limit=10&digest=false`
4. Summarize what the user asked from their watch/phone and what the CLI agent answered or modified.
