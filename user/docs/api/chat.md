# Chat and session selection

Use `POST /chat` with a JSON `prompt`. Optional `session_id` and `selected_cli` guard against a stale client. The selected CLI must be authenticated. An explicit standalone `@agy`, `@claude` or `@codex` chooses that CLI for the turn. When multiple addresses are present the first CLI address wins. External-only messages to `@dev`, `@pc` or `@ext` can still be recorded without starting an on-device CLI.

HTTP 409 returns `ok: false` and an error code. On `agent_unavailable`, ask the user to sign in or choose another agent. On `session_changed`, recheck the destination before sending. On `session_busy`, wait for the turn to finish. Do not automatically interrupt, change providers or replay a potentially completed action.

`GET /sessions` returns optional `cli` and `model` fields alongside the summary. An empty model means the CLI default. `GET /entries` returns the corresponding `session_id`. Chat creation, switching, clearing and active-session deletion can return `session_busy`. Use `POST /sessions/switch` with an `id` only when the intended chat is known. Creating and switching return `session_id`. With `entries_last` (1-200) in the request they also return `title`, `running`, `selected_cli`, `selected_model`, `entries_rev` and the latest `entries`, in the format of `GET /entries`.

## Entry timing

Chat entries from `GET /entries`, `session_read`, mention matches and completed chat replies can include `created_at_ms` (Unix epoch milliseconds) and `duration_ms` (elapsed milliseconds for a tool). Missing timing is unknown, including for legacy entries. Zero is a valid duration. CLI timing uses a reported duration or the observed interval between matching events. A CLI wrapper and an underlying MCP call can overlap. Do not add their durations together.
