# me.things v2

A clean, standalone Android agent app that lets an AI inhabit your phone:
- **USB-Serial & MicroPython (M5Stack / ESP32 / Arduino)**: First-class `usb-serial-for-android` driver support (CP210x, CH34x/CH9102, FTDI, ESP32-S3/C3 native CDC-ACM), persistent serial sessions, ESP32 DTR/RTS reset, and a built-in **MicroPython Raw REPL** client (`mpy_exec`, `mpy_put_file`, `mpy_get_file`, `mpy_list_files`, `mpy_soft_reset`).
- **Android OS Possession**: `AccessibilityService` (UI tree inspection, tap/swipe/type, global actions, API 30+ `takeScreenshot` for vision) and `NotificationListenerService`.
- **Minimal Standalone Agent Runtime**: Pure Kotlin + Jetpack Compose + OkHttp (Anthropic Claude & OpenAI-compatible APIs with multimodal screenshot support), running in a foreground service with zero NDK/Python/SSH/P2P bloat.

## Build

```bash
cd android
./gradlew assembleDebug testDebugUnitTest
```
