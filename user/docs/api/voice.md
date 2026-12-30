# Android speech tools

Antigravity, Claude Code and Codex share these MCP tools. The Android app must be in the foreground for recognition. Ask the user to grant microphone permission in the app and approve the card in the chat for each listening session. The card shows the destination, duration and whether system network speech services are allowed. Leaving the app or pressing Stop ends listening. A voice stop does not undo an action or cancel an agent turn already submitted.

## Input

- `stt_status({"language":"ja-JP"})` returns `foreground`, `microphone_granted`, `active`, `on_device_available`, `android_on_device_available`, `system_available`, `tinyasr_available`, `tinyasr_ready`, `tinyasr_languages`, and `tinylid_ready`. Availability does not guarantee installation of the requested language.
- `stt_listen({"language":"ja-JP","timeout_ms":15000})` waits for one final utterance. Read `text` on success. The total listening limit defaults to 20 seconds and can be set with `duration_sec` up to 60.
- `stt_start({"language":"ja-JP","duration_sec":120})` starts bounded continuous recognition after approval. Save the returned `session_id` and `revision`. Use one session per conversation.
- `stt_read({"session_id":"<id>","after_revision":3,"wait_ms":8000})` returns a snapshot immediately when the revision differs, or waits for a change up to 10000 ms. Pass the last observed revision on the next call. Replace the displayed `partial` on each update. It can change or be empty, depending on the engine. Never treat it as a command. `text` holds the latest 16000 characters of finalized speech. Do not append the entire snapshot to previous results. `turns` counts accepted utterances.
- `stt_stop({"session_id":"<id>"})` stops capture and returns finalized speech. It discards unconfirmed partials.
- `stt_transcribe_file({"path":"/files/mic_123.m4a","language":"auto","beam":4,"include_words":false})` transcribes a local audio file (`.wav`, `.m4a`, `.mp3`, `.ogg`) offline using an installed `tinyasr` model. Set `language:"auto"` (or omit it) to detect the spoken language automatically when `tinylid` is installed.
- `stt_detect_language({"path":"/files/mic_123.m4a","candidates":"ja,en,zh"})` identifies the spoken language of a local audio file offline using `tinylid` (78 languages).

A session is scoped to its chat. Only the latest finished session is available for up to 60 seconds, or until another session starts. Keep the opaque session ID private. The microphone is exclusive with `audio_record`.

Common options include `language` (BCP 47, defaults to the device locale), `on_device` (default true), `engine` (`auto` default — prefers an installed offline `tinyasr` model before falling back to Android SpeechRecognizer — or explicit `tinyasr` / `android`), `chat_id` (optional expected chat), `wake_phrase` (optional required prefix for every utterance) and `timeout_ms` (1000-60000 per attempt). Continuous modes default to 180 seconds with a maximum of 600 seconds including agent processing and playback. A wake phrase filters recognized speech inside an approved session. It does not listen while the app is closed. Offline `tinyasr` language packs and `tinylid` are downloaded on demand from the Voice settings modal in the app.

## Output

- `tts_voices({"language":"ja"})` lists voices with `name`, `language`, `installed` and `network_required`. Omit the language to list all voices. Japanese includes the built-in offline `kome-mio` voice (`engine: "kome-tts"`), which is used by default for Japanese when `voice` is omitted.
- `tts_speak({"text":"Hello.","language":"en-US","rate":1.1,"pitch":1.0,"wait":true})` waits for playback completion. Without `wait`, `queued` only means the engine accepted the request. Set `voice` to a listed name to select it explicitly (for example `"kome-mio"` or an Android TTS voice name), or to `"system"` for the voice chosen in Android's own settings. Rate ranges from 0.5 to 4.0 and pitch ranges from 0.5 to 2.0 (pitch applies to Android TTS voices). Playback timeout defaults to 60000 ms and accepts 1000-120000.
- For streaming output, submit complete clauses in order. The first call replaces current audio. Use `enqueue:true` for each following chunk, then `enqueue:true, wait:true` for the final chunk. Keep at most 32 pending utterances. `tts_stop({})` stops playback and releases pending waiters. During a spoken voice-chat reply this also ends voice mode.

## Hands-free chat

Call `voice_chat({"action":"start","language":"ja-JP","duration_sec":180,"on_device":true})`. Save the session ID and finish the current agent turn immediately. The phone waits for that turn to finish before listening. The selected CLI receives finalized utterances in the current chat. Responses are spoken as sentences become available. Do not invoke TTS separately for these turns. The microphone reopens after response generation and playback finish.

Use `voice_chat({"action":"status","session_id":"<id>"})` to check progress or `voice_chat({"action":"stop","session_id":"<id>"})` to end the session. Status includes `turns`, `revision`, `status` and `reason`. Status also accepts `after_revision` and `wait_ms`.

The default requires an on-device recognizer (an installed `tinyasr` model or Android's on-device recognizer) and local TTS voices (including built-in `kome-mio` for Japanese). If unavailable, tell the user which capability is missing. Never retry with `on_device:false` without explicit permission. System speech services may send audio or text online in this mode. Local speech processing still sends finalized voice-chat messages to the selected agent, which may use a cloud provider. The usual chat history applies.

## Web access

In a remote browser the microphone button and voice chat use the browser's microphone, not the phone's. For Japanese and English, recognition runs inside the browser with `tinyasr` (WebAssembly, served by the phone); audio is not sent anywhere. The model (34-41 MB) is downloaded once from GitHub into the browser's cache after the user agrees. The voice settings can switch to the browser's own Web Speech recognition, which may send audio to its maker. For Japanese speech output, the browser also runs `kome-tts` (`kome-mio`, WebAssembly served by the phone) offline by default, with browser `speechSynthesis` voices available as an alternative in Voice settings. Browsers allow the microphone only over HTTPS or on localhost, so use the relay link rather than a plain LAN address.
