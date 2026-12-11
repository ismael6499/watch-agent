---
name: watchagent-listen
description: Listen to WatchAgent PC Bridge sessions and live events from a primary IDE chat (Cursor, Antigravity, Claude Code, Codex) so the main conversation can follow prompts and responses triggered from the smartwatch or phone.
---

# WatchAgent Session Listener Skill

Use this skill when the user asks you to monitor, follow, or pull updates from WatchAgent CLI sessions (started from their smartwatch or phone) into this primary IDE chat.

## 1. Local Bridge Discovery & Auth

WatchAgent `pc-bridge` runs on `http://127.0.0.1:8765` (or custom port in `pc-bridge/config.json`) and stores its local API token in `pc-bridge/config.json` (`api_token`).

Read the port and token dynamically in a shell command (never hardcode tokens):

```bash
# Python one-liner to inspect active sessions and latest events
python - << 'PY'
import json, urllib.request
from pathlib import Path

cfg = json.loads(Path("pc-bridge/config.json").read_text(encoding="utf-8"))
base = f"http://127.0.0.1:{cfg['port']}"
headers = {"Authorization": f"Bearer {cfg['api_token']}"}

def get(path):
    req = urllib.request.Request(base + path, headers=headers)
    with urllib.request.urlopen(req, timeout=25) as r:
        return json.loads(r.read().decode("utf-8"))

print("EVENTS:", json.dumps(get("/api/events?limit=10"), indent=2))
print("SESSIONS:", json.dumps(get("/api/sessions?limit=5"), indent=2))
PY
```

If this workspace is not `watch-agent`, locate `config.json` under the user's `watch-agent/pc-bridge/config.json` or set `WATCHAGENT_BRIDGE_URL` and `WATCHAGENT_API_TOKEN`.

## 2. Long-Polling Live Updates (`/api/events/wait`)

To wait for new activity from the watch/phone without busy polling:

1. Read `latest_seq` from `GET /api/events?limit=1`.
2. Call `GET /api/events/wait?since=<latest_seq>&timeout=25`.
3. When `session.completed`, `session.error`, or `session.created` arrives for a `session_id`, fetch the full conversation turns with:
   `GET /api/sessions/<session_id>/messages?provider_id=<provider_id>&limit=10&digest=false`
4. Summarize what the user asked from their watch/phone and what that CLI agent changed or answered, then keep listening if the user asked for continuous monitoring.
