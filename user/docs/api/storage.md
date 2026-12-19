# Storage & I/O Health API

`me.things` provides storage diagnostics, Linux process disk-write monitoring (`/proc/<pid>/io`), and allowlisted cleanup without resetting Linux environments or deleting user data.

## Tools

### `storage_health`
Read-only diagnostic across Android and Linux (AVF / Termux). Available in `safe` and `full` `me.me` peer scopes.

- Arguments:
  - `max_age_days` (integer, optional, default `14`): Age threshold for deep cleanup estimates (old CLI logs and old shared files).
- Returns:
  - `status`: `"healthy"`, `"warning"`, or `"critical"`
  - `alerts`: Array of `{ code, level, detail }` (`android_low_storage`, `linux_low_storage`, `io_write_burst`, `reclaimable_bloat`)
  - `android`: `{ total_bytes, free_bytes, used_bytes, used_pct }`
  - `linux`: `{ available, total_bytes, free_bytes, used_bytes, used_pct }`
  - `io_monitor`: `{ available, total_5m_bytes, burst_alert, burst_threshold_bytes, top_writers: [{ pid, name, cmd, app_id, write_5m_bytes, total_write_bytes }] }`
  - `categories`: Categorized reclaimable storage (`tier: "safe"` vs `tier: "deep"`, `scope: "android"` vs `"linux"`, `bytes`, `count`)
  - `protected`: Informational sizes of protected data (never deleted)

### `storage_clean`
Reclaims space from allowlisted cache/log categories only. Restricted to local use and `full` `me.me` peer scope.

- Arguments:
  - `mode` (`"safe"` | `"selected"`, default `"safe"`):
    - `"safe"`: Removes expired Android temp caches & stale OTA APKs, prunes old `methings_chat_*.log` turn logs, tail-truncates oversized `.app.log` and `runner.log` (preserving the last 256 KB), and clears `pip`/`uv`/`npm`/`gradle`/`apt` package caches.
    - `"selected"`: Cleans only the explicitly supplied allowlisted category IDs (including deep categories such as `linux_cli_logs`, `linux_orphan_sessions`, or `android_shared_files_old`).
  - `categories` (string[], optional): Allowlisted category IDs when `mode="selected"`.
  - `max_age_days` (integer, optional, default `14`): Minimum age in days for deep cleanup categories.
  - `run_fstrim` (boolean, optional, default `true`): Best-effort `fstrim` after freeing Linux space.

## Protected Data Invariants
Cleanup NEVER deletes:
- Active chat sessions (`filesDir/sessions` and active `~/sessions/<id>`)
- Managed app packages and source code (`~/apps/` except oversized `.app.log` tails, `filesDir/web_apps`, `filesDir/js_lib`)
- Device Brain memory and settings (`filesDir/brain`, CLI auth/config files)
- User files in `~/workspace`
