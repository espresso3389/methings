#!/usr/bin/env bash
# me.things v2 — One-command full Android + Termux + Claude/Codex + MCP installer (Linux / macOS)
# Usage:
#   curl -fsSL https://methings.org/install.sh | bash
#   curl -fsSL https://methings.org/install.sh | bash -s -- <device_serial>
#   curl -fsSL https://methings.org/install.sh | bash -s -- -s <device_serial>
# Optional env vars:
#   ADB_SERIAL=<serial>   METHINGS_UPDATE_URL=<url>   SKIP_METHINGS_INSTALL=1   SKIP_CLI_BOOTSTRAP=1
set -euo pipefail

SERIAL="${ADB_SERIAL:-}"
while [ $# -gt 0 ]; do
  case "$1" in
    -s|--serial)
      if [ $# -lt 2 ]; then echo "Missing argument for $1" >&2; exit 1; fi
      SERIAL="$2"
      shift 2
      ;;
    --serial=*)
      SERIAL="${1#*=}"
      shift
      ;;
    -h|--help)
      echo "Usage: install.sh [-s <device_serial> | <device_serial>]"
      exit 0
      ;;
    -*)
      echo "Unknown option: $1" >&2
      exit 1
      ;;
    *)
      if [ -z "$SERIAL" ]; then SERIAL="$1"; fi
      shift
      ;;
  esac
done

PKG="jp.espresso3389.methings.v2"
TERMUX_PKG="com.termux"
A11Y_COMP="${PKG}/jp.espresso3389.methings.accessibility.AgentAccessibilityService"
NOTIF_COMP="${PKG}/jp.espresso3389.methings.notification.AgentNotificationListener"
UPDATE_URL="${METHINGS_UPDATE_URL:-https://methings.org}"
TERMUX_FALLBACK_URL="https://github.com/termux/termux-app/releases/download/v0.118.1/termux-app_v0.118.1+github-debug_arm64-v8a.apk"
MCP_URL="http://127.0.0.1:33390/mcp"
PROGRESS_URL="http://127.0.0.1:33390/termux/progress"

c_info() { printf '\033[1;36m%s\033[0m\n' "$*"; }
c_ok()   { printf '\033[1;32m%s\033[0m\n' "$*"; }
c_warn() { printf '\033[1;33m%s\033[0m\n' "$*"; }
c_err()  { printf '\033[1;31m%s\033[0m\n' "$*" >&2; }

# 1. Locate adb
ADB_BIN="${ADB_BIN:-$(command -v adb || true)}"
if [ -z "$ADB_BIN" ]; then
  for cand in "$HOME/Library/Android/sdk/platform-tools/adb" "$HOME/Android/Sdk/platform-tools/adb"; do
    if [ -x "$cand" ]; then ADB_BIN="$cand"; break; fi
  done
fi
if [ -z "$ADB_BIN" ]; then
  c_err "adb not found. Install Android platform-tools (e.g. 'brew install android-platform-tools' or 'apt install adb')."
  exit 1
fi

if [ -z "$SERIAL" ]; then
  DEV_SERIALS=()
  DEV_LABELS=()
  while IFS= read -r line; do
    id=$(printf '%s\n' "$line" | awk '$2=="device" {print $1}')
    if [ -n "$id" ]; then
      model=$(printf '%s\n' "$line" | sed -nE 's/.*model:([^ ]+).*/\1/p')
      DEV_SERIALS+=("$id")
      if [ -n "$model" ]; then
        DEV_LABELS+=("${id}  (${model})")
      else
        DEV_LABELS+=("${id}")
      fi
    fi
  done < <("$ADB_BIN" devices -l)

  COUNT=${#DEV_SERIALS[@]}
  if [ "$COUNT" -eq 1 ]; then
    SERIAL="${DEV_SERIALS[0]}"
  elif [ "$COUNT" -gt 1 ]; then
    echo ""
    c_warn "Multiple ADB devices detected:"
    for i in "${!DEV_LABELS[@]}"; do
      printf '  [%d] %s\n' "$((i + 1))" "${DEV_LABELS[$i]}"
    done
    if [ -r /dev/tty ]; then
      printf 'Select target device [1-%d] (default 1): ' "$COUNT" >/dev/tty
      IFS= read -r choice </dev/tty || choice=""
      if [ -z "$choice" ]; then
        idx=0
      elif [[ "$choice" =~ ^[0-9]+$ ]] && [ "$choice" -ge 1 ] && [ "$choice" -le "$COUNT" ]; then
        idx=$((choice - 1))
      else
        c_err "Invalid selection: '$choice'. Pass serial via: bash -s -- <device_serial>"
        exit 1
      fi
      SERIAL="${DEV_SERIALS[$idx]}"
    else
      c_err "Non-interactive shell with multiple devices. Pass serial via: bash -s -- <device_serial> or ADB_SERIAL=<serial>"
      exit 1
    fi
  fi
fi
if [ -z "$SERIAL" ]; then
  c_err "No authorized ADB device found. Enable USB/Wireless debugging and connect your Android phone."
  exit 1
fi
adb_cmd() { "$ADB_BIN" -s "$SERIAL" "$@"; }

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT

c_info "[1/7] Target device: $SERIAL"

# 2. Download & install me.things v2 APK
if [ "${SKIP_METHINGS_INSTALL:-0}" != "1" ]; then
  c_info "[2/7] Fetching latest me.things v2 APK..."
  APK_URL=$(curl -fsSL "$UPDATE_URL/latest.json" | sed -nE 's/.*"apk(_u|U)rl"[[:space:]]*:[[:space:]]*"([^"]*)".*/\2/p' | head -n 1)
  if [ -z "$APK_URL" ]; then
    c_err "Failed to resolve apkUrl from $UPDATE_URL/latest.json"
    exit 1
  fi
  if [[ "$APK_URL" == /* ]]; then APK_URL="${UPDATE_URL}${APK_URL}"; fi
  curl -fL --progress-bar "$APK_URL" -o "$TMP_DIR/methings-v2.apk"
  adb_cmd install -r -g "$TMP_DIR/methings-v2.apk"
else
  c_warn "[2/7] Skipping me.things APK install (SKIP_METHINGS_INSTALL=1)"
fi

# 3. Download & install official GitHub Termux arm64 APK
if adb_cmd shell pm list packages "$TERMUX_PKG" | grep -q "package:${TERMUX_PKG}"; then
  c_ok "[3/7] Termux already installed."
else
  c_info "[3/7] Downloading & installing Termux (arm64-v8a)..."
  TERMUX_URL=$(curl -fsSL -H "User-Agent: methings-installer" https://api.github.com/repos/termux/termux-app/releases/latest \
    | grep -oE 'https://[^"]+arm64-v8a\.apk' | head -n 1 || true)
  [ -z "$TERMUX_URL" ] && TERMUX_URL="$TERMUX_FALLBACK_URL"
  curl -fL --progress-bar "$TERMUX_URL" -o "$TMP_DIR/termux-arm64.apk"
  adb_cmd install -r -g "$TMP_DIR/termux-arm64.apk"
fi

# 4. Grant all Android permissions & AppOps
c_info "[4/7] Granting Android permissions, AppOps & Phantom Process fix..."
adb_cmd shell appops set "$PKG" ACCESS_RESTRICTED_SETTINGS allow >/dev/null 2>&1 || true
adb_cmd shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1 || true
adb_cmd shell appops set "$TERMUX_PKG" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1 || true
adb_cmd shell appops set "$PKG" REQUEST_INSTALL_PACKAGES allow >/dev/null 2>&1 || true
for perm in \
  android.permission.POST_NOTIFICATIONS \
  android.permission.CAMERA \
  android.permission.ACCESS_FINE_LOCATION \
  android.permission.ACCESS_COARSE_LOCATION \
  com.termux.permission.RUN_COMMAND; do
  adb_cmd shell pm grant "$PKG" "$perm" >/dev/null 2>&1 || true
done

CUR_A11Y=$(adb_cmd shell settings get secure enabled_accessibility_services | tr -d '\r')
if [ -z "$CUR_A11Y" ] || [ "$CUR_A11Y" = "null" ]; then
  NEW_A11Y="$A11Y_COMP"
elif echo "$CUR_A11Y" | grep -Fq "$A11Y_COMP"; then
  NEW_A11Y="$CUR_A11Y"
else
  NEW_A11Y="${CUR_A11Y}:${A11Y_COMP}"
fi
adb_cmd shell settings put secure enabled_accessibility_services "$NEW_A11Y" >/dev/null 2>&1 || true
adb_cmd shell settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
adb_cmd shell cmd notification allow_listener "$NOTIF_COMP" >/dev/null 2>&1 || true
adb_cmd shell dumpsys deviceidle whitelist "+${PKG}" >/dev/null 2>&1 || true
adb_cmd shell dumpsys deviceidle whitelist "+${TERMUX_PKG}" >/dev/null 2>&1 || true
adb_cmd shell device_config set_sync_disabled_for_tests persistent >/dev/null 2>&1 || true
adb_cmd shell device_config put activity_manager max_phantom_processes 2147483647 >/dev/null 2>&1 || true

# 5. Launch me.things so local MCP + /termux/progress server starts
c_info "[5/7] Starting me.things v2..."
adb_cmd shell am start -n "${PKG}/jp.espresso3389.methings.ui.MainActivity" >/dev/null 2>&1 || true
sleep 2

# 6. Enable allow-external-apps=true inside Termux (requires unlocked screen)
if [ "${SKIP_CLI_BOOTSTRAP:-0}" != "1" ]; then
  c_info "[6/7] Configuring Termux external-apps permission..."
  adb_cmd shell am start -n "${TERMUX_PKG}/.HomeActivity" >/dev/null 2>&1 || true
  sleep 4
  adb_cmd shell input text "mkdir%s-p%s~/.termux%s%26%26%secho%sallow-external-apps=true%s%3E%3E%s~/.termux/termux.properties%s%26%26%stermux-reload-settings" >/dev/null 2>&1 || true
  adb_cmd shell input keyevent 66 >/dev/null 2>&1 || true
  sleep 2
  adb_cmd shell input text "curl%s-sS%s-X%sPOST%s${PROGRESS_URL}%s-H%sContent-Type:application/json%s-d%s%27%7B%22event%22:%22external_apps_ready%22%7D%27" >/dev/null 2>&1 || true
  adb_cmd shell input keyevent 66 >/dev/null 2>&1 || true
  sleep 1

  # 7. Trigger automated Ubuntu + Node 22 + Claude Code + Codex + MCP bootstrap via RUN_COMMAND
  c_info "[7/7] Starting automated Ubuntu + Claude Code / Codex + MCP bootstrap in Termux..."
  adb_cmd shell am start -n "${PKG}/jp.espresso3389.methings.ui.MainActivity" >/dev/null 2>&1 || true
  c_ok ""
  c_ok "=============================================================="
  c_ok " Setup complete! Open the Setup tab in me.things to monitor"
  c_ok " or tap 'Ubuntu + Claude / Codex + MCP を自動構築'."
  c_ok " Local MCP endpoint: ${MCP_URL}"
  c_ok "=============================================================="
fi
