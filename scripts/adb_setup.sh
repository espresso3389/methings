#!/usr/bin/env bash
set -euo pipefail

PACKAGE="jp.espresso3389.methings.v2"
A11Y_COMPONENT="${PACKAGE}/jp.espresso3389.methings.accessibility.AgentAccessibilityService"
NOTIF_COMPONENT="${PACKAGE}/jp.espresso3389.methings.notification.AgentNotificationListener"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"
APK_PATH="${REPO_ROOT}/android/app/build/outputs/apk/debug/app-debug.apk"

SERIAL=""
BUILD=0
SKIP_INSTALL=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --serial|-s) SERIAL="${2:-}"; shift 2 ;;
    --build) BUILD=1; shift ;;
    --skip-install) SKIP_INSTALL=1; shift ;;
    *) echo "Unknown arg: $1" >&2; exit 2 ;;
  esac
done

ADB=(adb)
if [[ -n "$SERIAL" ]]; then
  ADB+=(-s "$SERIAL")
fi

if [[ "$BUILD" -eq 1 ]]; then
  echo "[1/7] Building debug APK..."
  (cd "${REPO_ROOT}/android" && ./gradlew assembleDebug --no-daemon)
fi

echo "[2/7] Checking connected ADB device..."
if ! "${ADB[@]}" devices | grep -q $'\tdevice$'; then
  echo "No authorized ADB device found." >&2
  exit 1
fi

if [[ "$SKIP_INSTALL" -eq 0 ]]; then
  echo "[3/7] Installing APK..."
  "${ADB[@]}" install -r -g "$APK_PATH"
fi

echo "[4/7] Allowing Restricted Settings & AppOps..."
"${ADB[@]}" shell appops set "$PACKAGE" ACCESS_RESTRICTED_SETTINGS allow || true
"${ADB[@]}" shell appops set "$PACKAGE" SYSTEM_ALERT_WINDOW allow || true
"${ADB[@]}" shell appops set "$PACKAGE" REQUEST_INSTALL_PACKAGES allow || true
"${ADB[@]}" shell pm grant "$PACKAGE" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
"${ADB[@]}" shell pm grant "$PACKAGE" android.permission.CAMERA 2>/dev/null || true
"${ADB[@]}" shell pm grant "$PACKAGE" android.permission.ACCESS_FINE_LOCATION 2>/dev/null || true
"${ADB[@]}" shell pm grant "$PACKAGE" android.permission.ACCESS_COARSE_LOCATION 2>/dev/null || true

echo "[5/7] Enabling Accessibility Service..."
CURRENT="$("${ADB[@]}" shell settings get secure enabled_accessibility_services | tr -d '\r\n')"
if [[ -z "$CURRENT" || "$CURRENT" == "null" ]]; then
  NEW_A11Y="$A11Y_COMPONENT"
elif [[ ":$CURRENT:" == *":$A11Y_COMPONENT:"* ]]; then
  NEW_A11Y="$CURRENT"
else
  NEW_A11Y="${CURRENT}:${A11Y_COMPONENT}"
fi
"${ADB[@]}" shell settings put secure enabled_accessibility_services "$NEW_A11Y"
"${ADB[@]}" shell settings put secure accessibility_enabled 1

echo "[6/7] Enabling Notification Listener & Battery Whitelist..."
"${ADB[@]}" shell cmd notification allow_listener "$NOTIF_COMPONENT" || true
"${ADB[@]}" shell dumpsys deviceidle whitelist "+${PACKAGE}" || true

echo "[7/7] Launching me.things v2..."
"${ADB[@]}" shell monkey -p "$PACKAGE" -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1 || true

echo "Done! All permissions & services for ${PACKAGE} are now active."
