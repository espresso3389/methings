# Android signing and OTA

The production package is `jp.espresso3389.methings.v2`. The signing certificate
matches alpha288 and the Android App Links entry on methings.org. Its SHA-256 is
`154c024b1374c2da55b3dfa4fd7d57b9a05a44ed46977b4c0bb10471e0cd624f`.
Keep this certificate when switching build types. Its original debug subject
is expected. The release manifest must have debugging disabled.

## Signing on GitHub

An authorized agent can run the complete signing test from a checkout using
GitHub CLI. A push alone never triggers this workflow.

```bash
gh workflow run sign-release.yml --repo espresso3389/methings --ref main -f keep_apk=false
```

1. Check the workflow and source revision before dispatch. The default source
   is the current main revision. For an in-place experiment, append
   `-f commit=<full-40-character-SHA>` for the reviewed source. Keep the workflow
   ref on main. A signed experimental app can inherit production data and permissions.
2. Use the run ID from the returned URL with
   `gh run watch <id> --repo espresso3389/methings --exit-status`.
   After tests pass, signing starts without a deployment review.
3. The build job runs Gradle and tests without signing credentials. A fresh job
   uses the signing script from main and Android Build Tools 36.0.0. It checks
   the package, debug flag, APK signature and certificate. The unsigned artifact
   expires after one day. Opting in to signed output makes it available through
   Actions in this public repository for seven days. Use `-f keep_apk=true`
   only when distribution of the artifact is intended. Signing never publishes OTA.
4. For a separately authorized OTA, increment the version before building.
   Download the signed artifact and check out the corresponding source revision.
   Run `./scripts/publish_release.ps1 -ApkPath ./app-release.apk -Notes "..."`
   with the existing local publisher configuration. Check the live manifest
   against the APK SHA-256 and version after publication.

Restrict the environment to the main branch without required reviewers.
Limit workflow dispatch and main write access to trusted actors. A workflow on
main can request the environment secrets without human intervention.
Keep `METHINGS_RELEASE_P12_B64` (base64 PKCS12,
alias `methings`) and `METHINGS_RELEASE_PASSWORD` in that environment only.
Keep an independent encrypted offline backup and store the recovery password
separately. GitHub Secrets cannot be read back through the settings page.

## Linux

Both GitHub jobs use Ubuntu 24.04 and Bash. Use JDK 21, Node 22, and Android
Build Tools 36.0.0 under `ANDROID_HOME`. Run the build without signing secrets.
On a trusted signing host, provide `METHINGS_RELEASE_P12` (path to the keystore)
and `METHINGS_RELEASE_PASSWORD` through a secret manager for the sign command.
The verify command only needs the public fingerprint in `scripts/release_cert.sha256`.

```bash
bash scripts/release_apk.sh build
bash scripts/release_apk.sh sign android/app/build/outputs/apk/release/app-release-unsigned.apk app-release.apk
bash scripts/release_apk.sh verify app-release.apk
```

## Windows verification and recovery

On the provisioned Windows account, the re-encrypted signing key is in
`%LOCALAPPDATA%\me.things\signing\release.p12`. The adjacent `password.dpapi`
is bound to the Windows user and machine. A copy of those two files alone is
insufficient for recovery on another PC. Keep the directory private. Local signing
events are recorded in `audit.log`. Use PowerShell and Android Build Tools 36.0.0.

```powershell
android/gradlew.bat -p android :app:assembleRelease
$dir = "android/app/build/outputs/apk/release"
./scripts/release_apk.ps1 -ApkPath "$dir/app-release-unsigned.apk" -SignedPath "$dir/app-release.apk"
./scripts/release_apk.ps1 -ApkPath "$dir/app-release.apk"
```

The last command verifies an APK without using a private key. An authorized
local `publish_release.ps1 -Build` also builds, signs and verifies before upload.

## Development builds

Debug builds use a separate key under `GRADLE_USER_HOME/methings`. Branch CI
uses a disposable key. Use a clean test device or emulator. These builds
cannot update a production installation. Uninstalling would lose private data
and Android Keystore credentials. Use a production-signed release for an
in-place test and check that a later OTA has a higher version code.
