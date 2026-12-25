# Android signing and OTA

The production package is `jp.espresso3389.methings.v2`. The signing certificate
matches alpha288 and the Android App Links entry on methings.org. Its SHA-256 is
`154c024b1374c2da55b3dfa4fd7d57b9a05a44ed46977b4c0bb10471e0cd624f`.
Keep this certificate when switching build types. Its original debug subject
is expected. The release manifest must have debugging disabled.

## Signing on GitHub

An authorized agent can run the complete signing test from a checkout using
GitHub CLI. Ordinary branch pushes never trigger a release.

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
   only when distribution of the artifact is intended. OTA defaults to `none`.

## OTA on GitHub

Run from main without a commit override. In check mode the signed APK goes
through the Worker routes using in-memory storage. The OTA job checks that
the publication secret is configured and reads the public version. It never
writes to the live service or tests the token against an admin endpoint.

```bash
gh workflow run sign-release.yml --repo espresso3389/methings --ref main -f ota=check
```

For an authorized public release, commit a higher `versionCode` and a fresh
`versionName` in `android/app/build.gradle.kts`. Push main first, then push
a new tag named `v<versionName>` at that main revision. The first paragraph
of an annotated tag becomes the public notes. A lightweight tag uses the
app name and tag as a fallback. Push one release tag at a time.

```bash
git push origin main
version=$(awk -F'"' '/^[[:space:]]*versionName[[:space:]]*=/ { print $2 }' android/app/build.gradle.kts)
git tag -a "v$version" -m "Describe the user-visible changes here."
git push origin "refs/tags/v$version"
```

The tag workflow starts `sign-release.yml` on main using the GitHub Actions
bot. Follow the second run through download verification. The tag must match
the dispatched commit and the signed APK version. Manual runs leave
`release_tag` blank and can only sign or rehearse. To retry a failed release,
check the live version first and rerun the failed jobs on the original run.

Publication transfers the signed APK through a public Actions artifact retained
for one day. A separate Ubuntu job verifies the
signer, package, debug flag and version. It uploads 10 MiB chunks, checks all
acknowledgements, commits the manifest, then verifies both `latest.json` and
the SHA-256 of the downloaded APK. Only one OTA job runs at a time.
If the job fails after the commit request, inspect the live manifest and
download before retrying. A committed version cannot be overwritten by this job.

Keep `METHINGS_PUBLISH_TOKEN` in the main-only `ota-publish` environment.
No publish token is passed to Gradle or the signer. The Windows publisher
remains available for recovery. Avoid concurrent manual publication.

## Signing credentials

Restrict `release-signing` to the main branch without required reviewers.
Limit workflow dispatch and main write access to trusted actors. A workflow on
main can request the environment secrets without human intervention.
Keep `METHINGS_RELEASE_P12_B64` (base64 PKCS12,
alias `methings`) and `METHINGS_RELEASE_PASSWORD` in that environment only.
Keep an independent encrypted offline backup and store the recovery password
separately. GitHub Secrets cannot be read back through the settings page.

## Linux

The GitHub jobs use Ubuntu 24.04 and Bash. Use JDK 21, Node 22, and Android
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
