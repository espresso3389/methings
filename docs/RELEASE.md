# Android signing and OTA

The production package is `jp.espresso3389.methings.v2`. The signing certificate
matches alpha288 and the Android App Links entry on methings.org. Its SHA-256 is
`154c024b1374c2da55b3dfa4fd7d57b9a05a44ed46977b4c0bb10471e0cd624f`.
Keep this certificate when switching build types. Its original debug subject
is expected. The release manifest must have debugging disabled.

Only `scripts/release_apk.sh build` and `publish_release.ps1 -Build` set
`methingsOfficial=true`, which gives the app the official icon. All other builds
get the green one. Signing and verification refuse an APK with the green icon.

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

To test a candidate version, add `-f preview_tag=v<versionName>` to the check
command. The workflow verifies the signed APK version and checks filename
availability without creating a tag, retaining a signed APK or publishing.

For an authorized public release, push any pending changes to main, then push
a new tag named `v<versionName>` on the current remote main commit. A release
needs no source changes or version bump commit. The first paragraph
of an annotated tag becomes the public notes. A lightweight tag uses the
app name and tag as a fallback. Push one release tag at a time.

```bash
git fetch origin main
version="<new version without the leading v>"
git tag -a -m "Describe the user-visible changes here." "v$version" origin/main
git push origin "refs/tags/v$version"
```

CI passes `methingsVersionName` and `methingsVersionCode` to Gradle for
this build only. The name is the tag without `v`. Tags in the original
`v2.0.0-alphaN` series use N as the Android code, which must exceed the live
code. Other versions, including beta and stable releases, use the live code
plus one. The publisher compares both fields with the signed APK and
rechecks the live version before writing. Untagged builds display
`0.0.0-dev`. Manual signed experiments reuse the live code for in-place
testing. Offline local builds default to code 290.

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

## The bootstrap

**On hold: do not push a `bootstrap-v` tag for now.** Google Play Protect blocks
the release build on the phone we tested, so publishing it would offer people an
app they cannot install. See
[Why there is no published APK](BOOTSTRAP.md#why-there-is-no-published-apk).
The process below works up to the rehearsal and is kept for later. Before the
first release, test the signed APK on a phone with Play Protect on.

The [bootstrap](BOOTSTRAP.md) (`org.methings.bootstrap`) is signed with the same
key and released on its own, only when it has changed. Its tags start with
`bootstrap-v`, for example `bootstrap-v0.1.0`. The same two workflows build it
instead of me.things. Its Android version code is the live one plus one,
starting at 1.

It is published as `methings-bootstrap-<version>.apk` with its own manifest,
[bootstrap.json](https://methings.org/bootstrap.json). It never writes
`latest.json`, which the in-app updater reads. The download page links to it
once it has been published.

The Worker with the `/bootstrap.json` route must be deployed first. The older
Worker would write the bootstrap into `latest.json`, so the version step and the
publisher both refuse to continue without that route. Do not roll the Worker back
past it while a bootstrap release is running. To check whether it is deployed:

```bash
curl -s https://methings.org/bootstrap.json   # no_bootstrap_published, or the manifest
```

Rehearse, then release after explicit authorization:

```bash
gh workflow run sign-release.yml --repo espresso3389/methings --ref main \
  -f ota=check -f preview_tag=bootstrap-v0.1.0
git tag -a -m "Describe the changes here." bootstrap-v0.1.0 origin/main
git push origin refs/tags/bootstrap-v0.1.0
```

Locally, use `bash scripts/release_apk.sh build bootstrap`. The Windows
scripts handle me.things only.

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
local `publish_release.ps1 -Build` requires explicit `-VersionName` and
`-VersionCode` for recovery. With `-ApkPath` the publisher reads the version
from the verified release APK. Development builds cannot be published.

## Development builds

Debug builds use a separate key under `GRADLE_USER_HOME/methings`. Branch CI
uses a disposable key. Use a clean test device or emulator. These builds
cannot update a production installation. Uninstalling would lose private data
and Android Keystore credentials. Use a production-signed release for an
in-place test and check that a later OTA has a higher version code.
