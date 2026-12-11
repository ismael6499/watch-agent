# WatchAgent Passive Context Sync

- **Never auto-poll on normal turns:** Do NOT run background polling loops against WatchAgent `pc-bridge` during ordinary requests.
- **On-demand sync only:** Only when the user explicitly mentions activity sent from their smartwatch or phone, or asks to check/sync WatchAgent sessions, perform a single lookup using the `watchagent-listen` skill (`GET /api/events` filtered by `parent_session_id` or `workspace_id`, then `GET /api/sessions/<id>/messages`) to bring those turns into the current conversation.
