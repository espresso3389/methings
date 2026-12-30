# v2 chat development

## Build and check

From the repository root on Windows, use PowerShell.

```powershell
android/gradlew.bat -p android :app:testDebugUnitTest :app:assembleDebug
$deps = Join-Path $env:TEMP "methings-webtest-210"
npm install --prefix $deps --no-audit --no-fund --ignore-scripts jsdom@26
$env:NODE_PATH = Join-Path $deps "node_modules"
node --test scripts/web_ui.test.cjs
```

Node 22+ and jsdom are test-only dependencies. The test runs the generated page with a mock bridge. For UI-only changes, run the Gradle task `:app:bundleDebugWebUi` before the Node test. QuickJS tests that need the Android native library may be skipped on the host.

## Internal WebView protocol

The local page and the remote relay use the same bundle. The default local URL is `http://127.0.0.1:33390/`. Never log prompts, attachment data, sign-in callbacks or tokens.

- `GET /sessions` includes optional `cli` and `model` per summary. Older sessions may omit both.
- `POST /sessions/new`, `POST /sessions/switch`, deleting the current session and `POST /chat/clear` reject a busy session with HTTP 409. The emergency stop remains explicit via `POST /cancel`.
- The UI opens a chat with `entries_last` in `POST /sessions/switch`, so one round trip is enough to draw it. It ignores polls until the answer arrives. Peers with an older version answer without `entries`; the UI then polls as before.
- Session files keep pictures of 8 KB or more in `files/sessions/images/<session>/` and refer to them with `imageRef`. Older files with inline pictures are converted in the background after an app start. Exports always contain the pictures.
- `POST /ui/cli/select` accepts `cli`, an optional `model` and an optional `session_id`. An empty model resets to the CLI default. A missing model retains the saved choice.
- `POST /ui/cli/refresh_models` returns request IDs in `requests` keyed by CLI. Match the ID against `GET /ui/state` under `termux.model_refresh`. A bare ID is pending. The suffixes `:ok` and `:error` indicate completion. An unsuccessful refresh keeps the previous list. The picker stops waiting after 30 seconds.
- `GET /ui/apps` lists the apps of one device. With `wake=0` it leaves a sleeping Linux environment alone, because waking it can turn the screen on. `packages_ok` is false when the packages in Linux could not be read, so only standalone HTML apps are listed. The Apps page calls it on this device and, with `wake=0`, on every online peer through `/peer/<id>/ui/apps`. It keeps the last peer lists in the browser's local storage to show apps on offline devices. A peer that has not granted Full scope answers `peer_scope_denied`.
- `POST /ui/apps/receive_handoff` accepts `title` and `prompt` from a paired device. It starts the agent in a new chat without switching the open one, posts an Android notification that opens that chat, and returns `session_id`, `session_title` and `chat_dispatched`. When the agent cannot start, `chat_error` gives the reason and the next message in that chat resumes the request. Senders fall back to `POST /chat` for peers whose app version lacks this route.
- Before sending an app, the UI calls `POST /ui/peers/version_check` with the peer `id`. `relation` is `older`, `newer`, `same` or `unknown`, and `can_update` tells whether the older side supports peer updates (it reports `update_offer` in `GET /peers/ping`).
  - Older peer: `POST /ui/peers/update_send` takes the same body as `/ui/creations/transfer` and holds the transfer. The peer receives `POST /peers/app_update/offer`, asks its user, updates and restarts. The transfer follows once its version matches and its agent is ready. Progress is in `GET /ui/state` under `peer_update.outgoing`; pending offers are under `peer_update.incoming`.
  - Newer peer: `POST /ui/app_update/from_peer` updates this device from the peer's installed APK.
  - The APK is copied in chunks over the LAN only, never through the relay. It must match the advertised SHA-256, this package, its signing certificate and a higher version code. A build that differs from the published release is replaced by the published one when that is as new. Otherwise (`trust` is `unlisted` or `offline`) the request needs `allow_unverified`.
  - Peers can offer an update but can never accept one, whatever their scope. `chat_only` peers cannot read the APK.
- The UI pairs `GET /entries` results with the active session ID. It saves text drafts in local storage in the app and in tab-scoped session storage in remote browsers. It keeps file attachments in memory only until the chat changes.

## Manual checks

1. On a phone and a desktop relay, check English and Japanese with narrow and wide layouts. Open two chats, select different models, type drafts, switch back and reload. Confirm the selection survives app restart. Drafts survive an app restart on the phone. In a remote browser they only persist for the current browser session. On the phone, also rotate the screen (and fold or unfold it) with unsent text and an attachment. Both must stay.
2. Request models from Codex and Antigravity. Test delayed completion, empty lists, closing the dialog and switching agents during refresh. A late reply must never reopen a dialog or overwrite custom input.
3. With an unavailable CLI, verify that the draft stays visible and no other provider receives the message. Choose a signed-in CLI explicitly before retrying.
4. While a turn runs, check that a switch is rejected and does not stop the turn. After completion, test rename, cancelled deletion, confirmed deletion and clearing history.

## Speech checks

- Check `stt_status` before testing. On a device without local recognition (`tinyasr` or Android on-device), verify that local mode remains unavailable until the user installs a `tinyasr` model or chooses system speech. Test permission denial and leaving the activity during the consent card, recognition and playback.
- On a remote browser over HTTPS/localhost, verify `tinyasr` (WASM) model download/caching and `kome-tts` (`kome-mio` WASM) Japanese playback, as well as switching to browser Web Speech / `speechSynthesis` in Voice settings.
- With consent, test a multi-sentence response with each CLI. Antigravity emits text deltas. Voice turns enable Claude partial messages. Codex exec supplies completed agent messages. Ensure final message events never repeat text already read. Verify that the microphone reopens only after the last utterance completes.
- Confirm that cancelling speech releases waiting tools and that changing chats ends recognition. Test `stt_read` with a revision timeout and verify incomplete transcripts never trigger agent actions.
- The private `voice_audit.log` contains timestamps, chat IDs, tool calls and lifecycle events. Keep transcripts and voice session IDs out of logs. `status.voice_chat_active` suppresses WebView auto-read during native voice conversations.
