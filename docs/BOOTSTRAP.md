# The bootstrap (experimental)

`android/bootstrap` is a small app that installs me.things signed with **this device's own key**, notices when it stops working, and brings it back. The design and its reasons are in [issue #60](https://github.com/espresso3389/methings/issues/60) and [PHILOSOPHY.md](PHILOSOPHY.md). It is not part of public releases. Try it only on a device where you can afford to lose the data of the me.things it installs.

| Part | Role |
| --- | --- |
| Bootstrap `org.methings.bootstrap` (`.dev` in debug builds) | Holds the signing key in Android Keystore, installs and starts the body, keeps the last working APK and snapshots of its data |
| Body `jp.espresso3389.methings.body` | me.things itself, renamed and signed on the device |

## Where the body comes from

1. The bootstrap reads `https://methings.org/latest.json`, downloads the APK, and checks both its SHA-256 and the official signing certificate.
2. It rewrites the package name, version and label in the binary manifest, because Android does not let an app signed with a different key replace the official one.
3. It signs the result with the device key and installs it, over Wireless debugging when paired and otherwise through the Android installer, which may ask the user.

A build of your own can be installed too. It is signed with the same key, so it replaces the current body and keeps its data. Only versions that contain `jp.espresso3389.methings.body.BodyService` are accepted.

The official app and the body use the same port and the same Linux home. The bootstrap therefore refuses to install an official version while the official app is installed. A debug bootstrap does not stop you from installing your own APK, so give such a build its own port and Linux home.

## Who trusts whom

- The bootstrap serves only the package `jp.espresso3389.methings.body`, and only if it is signed with the device key.
- The body looks at the app that installed it. It sends 32 random bytes and accepts that app as its bootstrap only if the answer is signed with the key that signed the body itself. No bootstrap certificate is built in, so anyone can build their own bootstrap.
- In the official app, whose package name is unchanged, none of this runs.

## Link between the two

The body calls the provider `<bootstrap>.vault`:

| Call | Meaning |
| --- | --- |
| `prove` (`nonce`) | Returns `proof`: SHA256withECDSA over `me.things body link v1\n` followed by the nonce |
| `heartbeat` (`code`, `state`) | The body's own server answers with the real page |
| open `deposit/<uuid>`, then `commit` | Hands over a snapshot, which is kept only if its SHA-256 matches |
| open `restore`, then `restored` | Takes a snapshot offered to exactly this version |
| `say` | Adds a line to the bootstrap's log |

After the heartbeat the body binds to `<bootstrap>.Guard` and hands over a binder. When the process dies, the bootstrap notices at once and starts the body again. If that fails twice, it installs the last working APK, first with the current data and then with up to three older snapshots.

Snapshots are made before every update and about once a day. The newest five and one for each of the last seven days are kept. They contain **everything the app stores on the Android side, including keys and tokens**, unencrypted, in the bootstrap's private storage. They are not the backup file described in [BACKUP.md](BACKUP.md) and never leave the device. Chats of the CLI agents and other files in Linux are not included.

## Limits

- Uninstalling the bootstrap deletes the key. The body keeps running but can no longer be updated. Save a backup file first.
- The bootstrap does not update itself.
- The body does not update itself. Its updates go through the bootstrap.
- `https://methings.org` links do not open the body, because Android checks them against the official package.
- Data is not moved from the official app. Use a backup file.

## Build

```sh
cd android
./gradlew :app:createDevelopmentKey
./gradlew :bootstrap:testDebugUnitTest :bootstrap:assembleDebug
```
