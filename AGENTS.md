# AGENTS.md

## Project Goal
Build an Android 14+ app that provides an agentic device environment with:
- Chromium/WebView-based GUI for IDE/agentic coding
- Cloud AI providers (Claude, OpenAI, Kimi, etc.) via built-in agent runtime
- Local HTTP service on device
- Explicit, user-granted access to local device resources
- Extensible agent framework

## Name & Philosophy
- `me.things` is coined from *methinks* (*thinks* -> *things*): an agent that goes beyond thinking to act directly on the user's real-world *things* under personal sovereignty (`me.`). `me.me` comes from *meme* (ideas, apps, memory, and context propagating and adapting like genes across *me* to *me* devices).
- See `docs/PHILOSOPHY.md` for the full design compass when weighing UX or architectural trade-offs.

## Current v2 implementation
- Target Android 14+ devices. Check `android/app/build.gradle.kts` for the actual minimum and target SDKs and ABI filters.
- `android/` is the Gradle root. Production Kotlin lives in `android/app/src/main/java/jp/espresso3389/methings/`. Unit tests mirror the package structure under `android/app/src/test/java/`.
- `MethingsApp.kt` wires the components. `ui/MainActivity.kt` opens the WebView. `service/AgentForegroundService.kt` maintains background execution.
- `service/DebugBridgeServer.kt` serves the UI, HTTP APIs and MCP on port 33390 by default. Preserve the loopback default and explicit remote access controls.
- `agent/AgentRunner.kt` manages chat state, streaming and dispatch. The default v2 configuration uses Antigravity, Claude Code or Codex through `service/TermuxBootstrapManager.kt` with Termux Ubuntu or Android Linux Terminal (AVF). The built-in LLM path also exists. Do not silently change the requested provider.
- `agent/SessionStore.kt` stores session JSON under the app's private sessions directory. Preserve legacy sessions and distinguish an absent model from an explicit empty default. Keep navigation separate from emergency stop.
- `agent/ToolRegistry.kt` dispatches tools. Check the device and script packages for native integrations and QuickJS. The Linux agent instructions and MCP configuration are provisioned by TermuxBootstrapManager.
- `cloudflare/update-worker/` contains web distribution and relay code. `scripts/` contains setup and release helpers. Never publish or deploy unless asked.

## Core Tenets
- User consent is required for any device/resource access.
- Clear separation: UI, local services, agent orchestration, provider SDKs.
- All sensitive actions must be audit-logged.
- Everything should run offline except explicit cloud calls.

## Agent Behavior (Product Goal)
- Outcome first: the agent should deliver the requested artifact/state change (e.g., a photo, a file, a running service), not a tutorial.
- Tool-driven: if the user asks to do something, the agent should use tools and/or write+run code to actually do it (no pretending).
- Minimal questions: only ask the user when consent is required or when a requested capability is not available yet.

## Web UI source of truth
- Edit `android/app/src/main/web/index.html` and the JavaScript files in the same directory. The template lists the execution order with `// include` directives inside a shared closure.
- Gradle bundles these into a single `www/index.html` for both WebView and the encrypted remote UI. Do not edit generated assets. Static icons and vendor assets live under `android/app/src/main/assets/www/`.
- Never use Android `AlertDialog`, `alert`, `confirm` or `prompt`. Show requests as a card in the chat (`devicecards.js`), or use the HTML dialogs in `dialogs.js`. The bootstrap has no WebView: ask on a page of its own (`Page.ASK` in `Main.java`). Use `i18n.js` for English and Japanese interface strings. Keep the offline UI independent of CDNs.
- For session routing and the internal WebView API, see `docs/DEBUGGING.md`. Agent-facing API changes belong in `user/docs/api/`.

## Conventions
- Favor ASCII only in source unless already using Unicode.
- Write all program code and documentation in English unless non-English text is strictly required.
- Add concise comments only when logic is non-obvious.
- Keep security prompts minimal but explicit.
- No silent elevation or background actions.
- Document agent-facing API changes in the corresponding Markdown reference. Keep internal UI and debug transport details separate.
- Use uv for host-side Python development. WSL requires explicit opt-in for the session.

## Security & Permissions
- All actions that touch filesystem, network, or shell must pass the permission broker.
- Maintain a per-session audit trail.
- Provide granular toggles (e.g., read-only FS, no network, no shell).
- Permissions and credentials use a plain Room DB; credentials are encrypted with Android Keystore (AES-GCM) and stored as ciphertext in the same DB.
- Credential keys live in Android Keystore and are removed on app uninstall; vault data is not intended to be backed up.

## Testing
- From `android/`, run `./gradlew :app:testDebugUnitTest :app:assembleDebug` (Windows uses `gradlew.bat`). Run the bundled UI test from the repository root as described in `docs/DEBUGGING.md`.
- Test permission and tool routing changes. Exercise both the local WebView and remote UI when available. Report skipped tests and unverified device-dependent paths.
- Only perform hardware, credential, network, or shell operations with the appropriate user consent. Never include sensitive payloads in test fixtures.

## Message a me.things agent over ADB
When the user asks to tell a device's agent something, use the app's `POST /chat` endpoint. Android's `cmd notification post` and `me notify` only notify the human. Sending a chat can start a real agent turn. For an informational handoff, request acknowledgment only and explicitly exclude further actions.

1. Use `adb devices -l` to select the authorized device. Verify its name with `adb -t <transport_id> shell settings get global device_name`. Use the same transport for every command. Never assume a previous transport ID is still valid.
2. Run `adb -t <transport_id> forward tcp:0 tcp:33390` and use the returned port at `http://127.0.0.1:<port>`. Keep the bridge local. Always remove just this forward in a `finally` block with `adb -t <transport_id> forward --remove tcp:<port>`.
3. Read `GET /sessions`. Match the intended conversation by title and ID, using `GET /sessions/search?q=<URL-encoded topic>` if needed. Confirm it is active and idle. Do not silently switch chats, interrupt a run or change providers.
4. Send UTF-8 JSON to `POST /chat` using the session's `id` and `cli` below. These fields guard against changes to the active chat and provider. Set the HTTP client timeout above `timeout_ms`.

```json
{"prompt":"<message>","sender":"@pc-codex","session_id":"<id>","selected_cli":"<cli>","trigger_cli":true,"interrupt":false,"wait":true,"timeout_ms":90000}
```

5. Check `ok`, `completed` and `reply` before reporting acknowledgment. On HTTP 409, recheck the session and agent state. After a timeout or incomplete reply, check the same chat via `GET /entries?last=5` and verify its `session_id` before considering a resend. Log only delivery metadata, never prompts, replies or credentials.

## Android OTA releases
Only publish when the user asks for a release. Pushing a new version tag starts production OTA automatically, with no manual approval. Ordinary branch pushes do not publish. See [docs/RELEASE.md](docs/RELEASE.md) for signing, verification and recovery.

1. Fetch `origin/main`, check existing tags and [latest.json](https://methings.org/latest.json), and check for active release runs. Choose a fresh version tag. CI derives `versionName` from the tag without the leading `v`. For `v2.0.0-alphaN`, choose N above the live Android version code. Other series use the live code plus one.
2. Run the tests above and push any intended changes to `main`. Verify that the release commit is the current remote `main` tip. Tag that commit directly. Do not edit Gradle or create a version bump commit.
3. Create an annotated tag on that exact commit with `git tag -a -m "<public release notes>" "v<versionName>" <commit-sha>`. Replace the placeholders. The first paragraph becomes the public OTA notes. Push only that tag with `git push origin "refs/tags/v<versionName>"`.
4. Follow `.github/workflows/release-tag.yml` and the `sign-release.yml` run it starts on `main`. Wait for the Linux build, tests, signing, OTA upload and download verification to finish. The first workflow only dispatches the second.
5. Verify the live manifest version and SHA-256 against the signed APK and public download. Report the tag, commit, workflow and APK links, and any skipped tests or unverified device paths.

The bootstrap in `android/bootstrap` is released separately with `bootstrap-v<x.y.z>` tags, only when the user asks for a bootstrap release. This is on hold because Google Play Protect blocks the release build. Read "The bootstrap" in [docs/RELEASE.md](docs/RELEASE.md) first.

For a rehearsal, run `gh workflow run sign-release.yml --repo espresso3389/methings --ref main -f ota=check` without pushing a tag. Optionally add `-f preview_tag=v<versionName>` to test version injection. Leave `release_tag` blank on manual runs. If publication fails, check the live manifest and download before retrying failed jobs. Never move a published tag or overwrite a live version.

## Repo Notes
- `third_party/libuvc` may appear as persistent local/untracked workspace noise. Ignore it during normal commit/push unless you are intentionally updating that component.
