# Robot Hardware & Autonomous SLAM Profile (Verified)

This file permanently records the empirically verified hardware wiring and driving parameters
so any external CLI harness (Antigravity `agy`, Claude Code `claude`, OpenAI Codex `codex`)
connecting to `me.things` MCP (`http://127.0.0.1:33390/mcp`) can drive the robot safely from turn 1.

## 1. M5Stack Atom Matrix + TC1508A Motor Pinout (G21 Revision)
- USB Serial: `115200` baud; ALWAYS use `mpy_exec` (never `serial_write`).
- **PWM Frequency**: `500 Hz` (`duty_u16(0..65535)`). Do NOT use 20kHz (TC1508A loses torque).
- **Watchdog**: `Timer(0)` `ONE_SHOT` `950ms` calling `stop()`.
- **Verified Pins** (note: `G22` is hardware-dead; moved to `G21`):
  - **Left Motor (`l`)**: `Pin 19` = REV, `Pin 21` = FWD
  - **Right Motor (`r`)**: `Pin 33` = REV, `Pin 23` = FWD
- **Forward direction**: `drv(+l, +r)` moves toward the rear camera (`fwd_speed_mps > 0`).

## 2. Driving & Anti-Tip Control Parameters
- **Soft-Launch Ramp**: `0.62` for first `220ms` -> `0.84` cruise (`0.68` when `center_m < 0.95m`).
- **Heading-Hold Steering**:
  - `err = angleDiff(yaw, targetYaw)`
  - `err > 3` (drifted right/CW): boost right (`vr = min(0.92, base + 0.08)`), slow left (`vl = max(0.25, base - err * 0.022)`).
  - `err < -3` (drifted left/CCW): boost left (`vl = min(0.92, base + 0.08)`), slow right (`vr = max(0.25, base - (-err) * 0.022)`).
- **Anti-Tip Soft-Brake**: NEVER jump directly from forward to reverse!
  - Insert `stop()` for `160ms`, then gentle reverse `-0.56` (`160ms`) -> `-0.72` (`300ms`), then `stop()` `120ms` before `TURN` (`±0.78`).
- **Auto Tip-Over Resume**:
  - Pause motors & mission timer when `st.tipped_over === true`, speak TTS prompt, and auto-resume after upright continuously for `1.2s`.

## 3. ARCore SLAM & Target Search Best Practices
- Use `ar_slam_start({ reset_map: true/false })` + `ar_slam_state()` (`pose`, `clearance.{left_m,center_m,right_m}`, `fwd_speed_mps`, `bump_detected`, `tipped_over`).
- Use `slam_next_frontier({ mode: "far", force_new: false })` ONLY on obstacle bounce (`REVERSE -> TURN`), never mid-cruise.
- For visual target search: snap `camera_capture({ max_edge: 640 })` every `0.9s`, stitch 4 frames via `camera_stitch({ columns: 2, max_edge: 1280 })`, and run 2-step crisp `1024px` still confirmation on any hit.
