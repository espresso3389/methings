# Browser OAuth and Device Flow Authentication

Use `browser_device_auth` for OAuth 2.0 Device Authorization Grant sign-ins (for example `cf auth login`, `gh auth login`, `aws sso login`, `codex`, or `tailscale`).

## Tool: `browser_device_auth`

- `action`: `"start"` (default), `"status"`, or `"cancel"`.
- `url`: Verification URL (optional when `cli_output` contains a verification URL).
- `code`: One-time user code (optional when `cli_output` contains the code).
- `cli_output`: Raw stdout/stderr from a CLI login command. The tool strips ANSI escapes and extracts both the verification URL and one-time code.
- `label`: Optional human-readable label (for example `"Cloudflare CLI"`).
- `custom_tab`: Open in an in-task Chrome Custom Tab (`true` by default).
- `auto_fill`: Start a non-blocking Accessibility watcher that pastes the one-time code once the browser verification input appears (`true` by default).
- `timeout_sec`: Maximum watcher duration in seconds (`90` by default, clamped to `10..300`).

`browser_device_auth` returns immediately without blocking the current turn. When Accessibility is enabled, the watcher waits cleanly through intermediate sign-in pages (email/password/passkey screens) and pastes the code into single-box or segmented multi-box verification inputs.

## Security Boundaries

- Never targets browser address/search bars, password fields, email/username fields, or non-browser apps.
- Never clicks OAuth authorization or consent buttons (`Allow`, `Authorize`, `Approve`, `Grant`). The user remains the explicit human-in-the-loop for granting account permissions.
- Gated identically to `open_url` and `app_bring_to_front` in `me.me` peer scope enforcement (`full` scope only; denied in `safe` and `chat_only` scopes).

## Non-Blocking CLI Login Pattern

1. When a CLI supports a localhost OAuth callback (for example `cf auth login --no-device --no-browser`), prefer it so no one-time code entry is required.
2. For Device Flow CLIs, detach the login process instead of keeping a shell tool waiting for 5 minutes (which blocks chat replies until the code expires), capture the initial URL and code output, and invoke `browser_device_auth`.
3. Call `app_bring_to_front` once authentication completes to close the in-task Chrome Custom Tab and return to `me.things`.
