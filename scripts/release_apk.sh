#!/usr/bin/env bash
# Build without secrets. Sign or verify on a separate, trusted host.
set +x
set -euo pipefail
umask 077
here=$(cd -- "$(dirname -- "$0")" && pwd)
die() { echo "$*" >&2; exit 1; }

case "${1:-}" in
  build)
    [[ $# == 1 || "$*" == 'build bootstrap' ]] || die "Usage: $0 build [bootstrap]"
    unset METHINGS_RELEASE_P12_B64 METHINGS_RELEASE_PASSWORD METHINGS_RELEASE_P12
    cd "$here/.."
    if [[ "${2:-}" == bootstrap ]]; then
      sh android/gradlew -p android :bootstrap:testDebugUnitTest :bootstrap:assembleRelease --no-daemon
      sha256sum android/bootstrap/build/outputs/apk/release/bootstrap-release-unsigned.apk
      exit 0
    fi
    sh android/gradlew -p android :app:testDebugUnitTest :app:bundleDebugWebUi :app:assembleRelease --no-daemon -PmethingsOfficial=true
    deps=$(mktemp -d)
    trap 'rm -rf -- "$deps"' EXIT
    npm install --prefix "$deps" --no-audit --no-fund --ignore-scripts jsdom@26
    NODE_PATH="$deps/node_modules" node --test scripts/web_ui.test.cjs
    node --check cloudflare/update-worker/src/index.js
    sha256sum android/app/build/outputs/apk/release/app-release-unsigned.apk
    exit 0
    ;;
  sign) [[ $# == 3 ]] || die "Usage: $0 sign UNSIGNED.apk OUTPUT.apk" ;;
  verify) [[ $# == 2 ]] || die "Usage: $0 verify SIGNED.apk" ;;
  *) die "Usage: $0 build [bootstrap] | sign UNSIGNED.apk OUTPUT.apk | verify SIGNED.apk" ;;
esac

sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
[[ -n "$sdk" ]] || die "Set ANDROID_HOME."
tools="$sdk/build-tools/36.0.0"
pin=$(tr -d '\r\n' < "$here/release_cert.sha256")
[[ "$pin" =~ ^[0-9a-f]{64}$ ]] || die "Invalid release fingerprint."
manifest() {
  local info
  info=$("$tools/aapt" dump badging "$1")
  [[ "$info" == "package: name='jp.espresso3389.methings.v2' versionCode="* ||
     "$info" == "package: name='org.methings.bootstrap' versionCode="* ]] || die "Unexpected APK package."
  # The official app must not go out with the icon of a self-built one.
  "$tools/aapt" dump xmltree "$1" AndroidManifest.xml | awk '
    /android:icon\(/ && !icon { split($0, a, "="); icon = a[2] }
    /methings\.OWN_ICON"/ { found = 1 }
    found && !own && /android:resource\(/ { split($0, a, "="); own = a[2] }
    END { exit (icon == "" || icon == own) }' || die "This APK does not have the official icon."
  if grep -q '^application-debuggable' <<< "$info"; then die "Refusing debuggable APK."; fi
  head -n 1 <<< "$info"
}
verify() {
  local report certs
  manifest "$1"
  report=$("$tools/apksigner" verify --print-certs "$1")
  certs=$(awk '/^Signer #[0-9]+ certificate SHA-256 digest: / {print $NF}' <<< "$report")
  [[ "$certs" == "$pin" ]] || die "Unexpected APK signing certificate."
  echo "Verified release signer SHA-256 $pin"
  sha256sum "$1"
}

if [[ $1 == verify ]]; then
  verify "$2"
  exit 0
fi

[[ ! -e "$3" && ! -L "$3" ]] || die "Output already exists."
: "${METHINGS_RELEASE_PASSWORD:?Missing release password}"
manifest "$2"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
if [[ -n "${METHINGS_RELEASE_P12_B64:-}" ]]; then
  printf '%s' "$METHINGS_RELEASE_P12_B64" | base64 --decode > "$work/key.p12"
  unset METHINGS_RELEASE_P12_B64
  key="$work/key.p12"
else
  key=${METHINGS_RELEASE_P12:?Provide a PKCS12 path or base64 secret}
fi
"$tools/apksigner" sign --ks "$key" --ks-key-alias methings \
  --ks-pass env:METHINGS_RELEASE_PASSWORD --v4-signing-enabled false \
  --out "$work/signed.apk" "$2"
unset METHINGS_RELEASE_PASSWORD
verify "$work/signed.apk"
mv -- "$work/signed.apk" "$3"
