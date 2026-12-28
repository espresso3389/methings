# UI Automation & Safety Tools

Agent-facing MCP tools for inspecting and controlling Android apps through the Accessibility Service, with built-in token-saving options and user-controlled safety guards.

## Safety Policy & Guards

All UI tools respect the user's policy in **Settings -> UI Control & Safety**:

- **One-tap Pause**: When paused (from Settings or the persistent notification shade), all UI read and action tools return `[ui_paused]`.
- **App Access Mode**:
  - `blocklist` (default): Allows apps except those in the blocklist.
  - `allowlist`: Only allows apps explicitly listed in the allowlist.
  - `unrestricted`: Allows all apps (independent password/self/lock-screen toggles still apply).
- **Password Protection** (default ON): `screen_tree` replaces password field text with `[REDACTED]`, and `ui_type` blocks typing into password fields.
- **Self-UI Protection** (default ON): Blocks direct taps/actions on `me.things` itself while still allowing reads.
- **Lock-Screen Protection** (default ON): Blocks normal UI access while the device is locked; use `ui_unlock` only when explicitly enabled by the user.

## Tools

### `screen_tree`

Reads the active window's UI elements with optional filtering, container collapsing, and UI stability waiting.

- `max_nodes` (integer, default `120`, range `10..300`)
- `query` (string, optional): Case-insensitive filter matching text, content description, hint, or view ID.
- `actionable_only` (boolean, default `false`): Return only clickable, editable, or scrollable nodes.
- `text_only` (boolean, default `false`): Minimal label-only format.
- `collapse_containers` (boolean, default `true`): Omit unlabeled wrapper containers around labeled descendants.
- `compact` (boolean, default `true`): Compact text output (`false` returns JSON).
- `wait_ms` (integer, default `0`, max `10000`): Wait for content or `query` match to appear.
- `wait_for_stable_ms` (integer, default `0`, max `3000`): Wait until the UI layout stops changing for this duration.

### `screen_capture`

Captures a screenshot via Accessibility (`max_edge` default `1080`, `jpeg_quality` default `75`).

### `ui_tap`

Taps by `index` (from the latest `screen_tree`), `target` (direct text / contentDesc / hint / viewId), or `(x, y)` pixels.

- `long_press` (boolean, default `false`) or `duration_ms` (`50..2000`)
- `allow_clickable_parent` (boolean, default `true`): When tapping a non-clickable text node, taps its enclosing clickable parent.
- `wait_ms` / `wait_for_stable_ms`: Optional waiting before tapping `target`.

### `ui_type`

Enters `text` into an editable field specified by `index`, `target`, or the currently focused editable field.

- `clear` (boolean, default `false`): Clears existing text before setting new text.
- `wait_ms` (integer, default `0`, max `10000`): Wait for `target` field to appear.

### `ui_swipe`, `ui_scroll`, `ui_gesture`

- `ui_swipe`: Two-point swipe `(x1, y1)` -> `(x2, y2)` with `duration_ms`.
- `ui_scroll`: Directional scroll (`down`, `up`, `left`, `right`).
- `ui_gesture`: Advanced gestures with `mode` (`drag`, `path`, `pinch`), `points` (`[[x, y], ...]`), optional `second_points` (for `pinch`), `hold_ms` (for `drag`), and `duration_ms`.

### `ui_global_action`

Performs a global Android action: `back`, `home`, `recents`, `notifications`, `quick_settings`, `lock_screen`, `take_screenshot`, `dismiss_notification_shade`.

### `ui_batch`

Executes `1..8` UI steps in a single tool call to reduce latency and token usage.

- `mode`: `"sequence"` (default, stops on first failure) or `"parallel"` (read-only `tree` queries).
- `steps`: Array of step objects (`action`: `tap`, `type`, `swipe`, `scroll`, `gesture`, `global_action`, `open_app`, `wait`, `tree`, plus optional `delay_ms` and `wait_for`).
- `return_tree` (boolean, default `true`): Appends a final compact `screen_tree` snapshot.
- Nesting (`ui_batch` inside `ui_batch`) and `ui_unlock` are disallowed inside batches.

### `ui_unlock`

Zero-argument (`{}`) local screen unlock using credentials stored exclusively in Android Keystore. Requires explicit user opt-in in **Settings -> UI Control & Safety**; credentials are never returned to the agent.
