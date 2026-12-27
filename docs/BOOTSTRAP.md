# The bootstrap (experimental)

`android/bootstrap` is a small app that installs me.things signed with **this device's own key**, notices when it stops working, and brings it back. The design and its reasons are in [issue #60](https://github.com/espresso3389/methings/issues/60) and [PHILOSOPHY.md](PHILOSOPHY.md). It is not part of public releases. Try it only on a device where you can afford to lose the data of the me.things it installs.

| Part | Role |
| --- | --- |
| Bootstrap `org.methings.bootstrap` (`.dev` in debug builds) | Holds the signing key in Android Keystore, installs and starts the body, keeps the last working APK and snapshots of its data |
| Body `jp.espresso3389.methings.body` | me.things itself, renamed and signed on the device |

## Where the body comes from

1. The bootstrap reads `https://methings.org/latest.json`, downloads the APK, and checks both its SHA-256 and the official signing certificate.
2. It rewrites the package name, version and label in the binary manifest, because Android does not let an app signed with a different key replace the official one.
3. It signs the result with the device key and installs it through the Android installer, which always asks the user to confirm.

A build of your own can be installed too. It is signed with the same key, so it replaces the current body and keeps its data. Only versions that contain `jp.espresso3389.methings.body.BodyService` are accepted.

The official app and the body use the same port and the same Linux home, so only one of them may run. While the official app is installed, the bootstrap accepts only versions that know how to sleep (they contain `jp.espresso3389.methings.move.MoveProvider`).

## When the user is asked

- **New versions**, official or your own: every time, first in the bootstrap and then by Android. The bootstrap does not hold the permission for silent updates.
- **Repairs** (putting back the last working version): also every time, unless the user has paired Wireless debugging **and** answered yes to "Repair without asking?". The switch on the main screen takes that back. The bootstrap first explains that this is the way back, because Android's own screen looks the same as for a new version. If nobody is there to answer, a notification asks once. After that, or after "Repair later", the main screen offers a Repair button.
- Starting a body that has stopped needs no installation and is not asked about.

## Beside the official app: one awake, one asleep

A new body starts **asleep** next to an official app: no server, relay, trigger or agent, only a screen that offers to move in. Moving works the same way in both directions and is always started in the app that sleeps:

1. The sleeping app shows a 4-digit number and opens `HandOverActivity` in the other one. The user compares the numbers and agrees. While the agent is working this is refused.
2. The app in use packs its data and issues a ticket that only the other package can use, for 10 minutes.
3. The sleeping app fetches the data through `MoveProvider`, checks it, and unpacks it beside its own. Files exchanged in chats are streamed one by one; those it already has are skipped.
4. It asks the other app to `commit`. That app refuses if a chat, memory or chat file has changed since step 2. Otherwise it writes down that it is asleep, answers, and ends its process.
5. The sleeping app restarts, swaps the data in before anything reads it, and is now the one in use.

A move that is cut short before step 4 changes nothing. After it, the next start of the receiving app asks again, gets the same answer and completes the move. If there is no answer, it stays asleep. At no point do both act as this device.

Everything a snapshot holds moves along, including API keys, the `me.me` identity and the ADB key, plus the chat files. Triggers stay as they are. Android permissions belong to each app and must be granted again. The giving app keeps its copy, so a move needs room for a second one.

Each app keeps `awake` or `asleep` and a number in `no_backup/move/turn`. The number grows with every change. If two apps ever both believe to be awake, the one with the lower number goes to sleep. An app can be woken with its older data only when the other one is gone, asleep, or (seen from the official app) does not answer or does not run. If the other one starts later after all, its number is lower and it goes to sleep.

## Who trusts whom

- The bootstrap serves only the package `jp.espresso3389.methings.body`, and only if it is signed with the device key.
- The body looks at the app that installed it. It sends 32 random bytes and accepts that app as its bootstrap only if the answer is signed with the key that signed the body itself. No bootstrap certificate is built in, so anyone can build their own bootstrap.
- For a move, the body accepts only an app with the official certificate. The official app cannot know the key of this phone, so it remembers the certificate of the body the user first agreed to, and refuses any other.
- In the official app, whose package name is unchanged, the link to the bootstrap does not run.

## Link between the two

The body calls the provider `<bootstrap>.vault`:

| Call | Meaning |
| --- | --- |
| `prove` (`nonce`) | Returns `proof`: SHA256withECDSA over `me.things body link v1\n` followed by the nonce |
| `heartbeat` (`code`, `state`, `asleep`) | The body's own server answers with the real page, or the body is asleep and may end at any time |
| `waking` | A sleeping body is about to start for real, and has to be rescued if that fails |
| open `deposit/<uuid>`, then `commit` | Hands over a snapshot, which is kept only if its SHA-256 matches |
| open `restore`, then `restored` | Takes a snapshot offered to exactly this version |
| `say` | Adds a line to the bootstrap's log |

After the heartbeat the body binds to `<bootstrap>.Guard` and hands over a binder. When the process dies, the bootstrap notices at once and starts the body again. If that fails twice, it installs the last working APK (see "When the user is asked"), first with the current data and then with up to three older snapshots. Snapshots from before the last move are not used, because the other app holds newer data.

Snapshots are made before every update and about once a day. The newest five and one for each of the last seven days are kept. They contain **everything the app stores on the Android side, including keys and tokens**, unencrypted, in the bootstrap's private storage. They are not the backup file described in [BACKUP.md](BACKUP.md) and never leave the device. Chats of the CLI agents and other files in Linux are not included.

## Limits

- Uninstalling the bootstrap deletes the key. The body keeps running but can no longer be updated. Save a backup file first.
- The bootstrap does not update itself. Install a newer one from methings.org over it. A build signed with another key cannot replace it.
- The body does not update itself. Its updates go through the bootstrap.
- `https://methings.org` links do not open the body, because Android checks them against the official package.
- Only an official release that contains `MoveProvider` can hand over its data. Debug builds with the official package name cannot, because their certificate differs.
- Going back needs an official app that understands the data of the newer version. Update the sleeping app first if it is older.
- A sleeping official app does not update itself.

## Get it

Once released, the download page on methings.org links to the APK, and `https://methings.org/bootstrap.json` describes the current version. It is signed with the official certificate and released separately from me.things, see [RELEASE.md](RELEASE.md#the-bootstrap).

## Build

```sh
cd android
./gradlew :app:createDevelopmentKey
./gradlew :bootstrap:testDebugUnitTest :bootstrap:assembleDebug
```
