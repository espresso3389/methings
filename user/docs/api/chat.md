# Chat and session selection

Use `POST /chat` with a JSON `prompt`. Optional `session_id` and `selected_cli` guard against a stale client. The selected CLI must be authenticated. An explicit standalone `@agy`, `@claude` or `@codex` chooses that CLI for the turn. When multiple addresses are present the first CLI address wins. External-only messages to `@dev`, `@pc` or `@ext` can still be recorded without starting an on-device CLI.

HTTP 409 returns `ok: false` and an error code. On `agent_unavailable`, ask the user to sign in or choose another agent. On `session_changed`, recheck the destination before sending. On `session_busy`, wait for the turn to finish. Do not automatically interrupt, change providers or replay a potentially completed action.

`GET /sessions` returns optional `cli` and `model` fields alongside the summary. An empty model means the CLI default. `GET /entries` returns the corresponding `session_id`. Chat creation, switching, clearing and active-session deletion can return `session_busy`. Use `POST /sessions/switch` with an `id` only when the intended chat is known.
