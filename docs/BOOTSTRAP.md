# The bootstrap (experimental)

`android/bootstrap` is a small app that installs me.things signed with **this device's own key**, notices when it stops working, and brings it back. The design and its reasons are in [issue #60](https://github.com/espresso3389/methings/issues/60) and [PHILOSOPHY.md](PHILOSOPHY.md). You build it yourself, there is no published APK. Try it only on a device where you can afford to lose the data of the me.things it installs.

| Part | Role |
| --- | --- |
| Bootstrap `org.methings.bootstrap` (`.dev` in debug builds) | Holds the signing key in Android Keystore, installs and starts the body, keeps the last working APK and snapshots of its data |
| Body `jp.espresso3389.methings.body` | me.things itself, renamed and signed on the device |

## Where the body comes from

1. The bootstrap reads `https://methings.org/latest.json`, downloads the APK, and checks both its SHA-256 and the official signing certificate.
2. It rewrites the package name, version and label in the binary manifest, because Android does not let an app signed with a different key replace the official one. It also switches to the green icon that every build except the official one has, so the two can be told apart.
3. It signs the result with the device key and installs it through the Android installer, which always asks the user to confirm.

A build of your own can be installed too. It is signed with the same key, so it replaces the current body and keeps its data. Only versions that contain `jp.espresso3389.methings.body.BodyService` are accepted.

The phone can make that build itself, in the Linux environment of me.things (ARM64 Ubuntu or Debian):

```bash
me apk self setup                 # once: JDK 21, Android SDK 36, source code in ~/methings
me apk self build --bootstrap     # the bootstrap
me apk self build                 # me.things itself, after committing changes on a branch in ~/methings, --test also runs the unit tests
```

It uses about 3 GB of storage, wants 5 GB free to begin with, and needs 2 GB of free memory, and stops when the phone runs out of memory. Where Linux has less than 6 GB of memory, as in the Linux Terminal of a phone with 8 GB, it uses less memory and builds the app in four steps. That is still tight: if Linux hangs, restart the phone and build again. Half-written files in Gradle's cache are removed first. Google builds `aapt2` for x86-64 only and the one in Ubuntu cannot read Android 16, so Google's runs through `qemu-user`. The SDK files are pinned by SHA-256, and the x86-64 libraries come from the distribution's signed archive.

me.things can hand over a build of itself: `me apk install app-debug.apk --note "What changed"`, run in its Linux environment. The bootstrap checks it and shows "A new version is ready" with the note, which is marked as the agent's words. Unless [automatic updates](#when-the-user-is-asked) are on, nothing is installed before the user agrees there and in Android's screen. The agreement covers exactly the APK that was shown. A newer build replaces one that is still waiting.

The agent is told what became of its build, in the chat it came from: installed, declined (with the reason if the user wrote one), stopped in Android's screen, failed to install, or put back because it did not start. In the last case the answer includes the error, if the app could still report one: the types, the messages cut to 200 characters, and the first places in the code. Such a message can quote data of the app. It goes only to the chat the build came from, and with it to the model of that agent. The bootstrap keeps this answer until me.things has passed it on, so it survives the restart. me.things waits while the agent is busy. If no agent is signed in, the answer is only shown in the chat.

The official app and the body use the same port and the same Linux home, so only one of them may run. While the official app is installed, the bootstrap accepts only versions that know how to sleep (they contain `jp.espresso3389.methings.move.MoveProvider`).

## When the user is asked

Easy Setup in me.things is the one time. It pairs Wireless debugging, and the body hands that pairing to the bootstrap. From then on nobody is asked:

- **New versions** go in over ADB, official ones as well as those the agent made. A copy of the data is made first, and a version that does not start is taken back. One that starts but behaves badly is not noticed.
- **Official releases** follow the setting for automatic updates in me.things. They never replace a body that was changed on this phone.
- **Repairs** put back the last working version.
- **Permissions** come along with a move: the app that takes over gets those the other one has, and unrestricted battery use.

The bootstrap shows the steps while this runs, on its screen and in a notification. If me.things was on the screen, the bootstrap takes its place until it is back. The result comes as a silent notification, and the last few stay on the main screen.

This also means that whoever controls the agent can replace me.things without anybody seeing it. The agent already has ADB at that point, so this adds convenience, not a new power. It can be turned off on the bootstrap's main screen, and a "no" there stays.

Without Easy Setup, or while Wireless debugging is off (often after a restart), the user is asked every time, first in the bootstrap and then by Android. The main screen first says that me.things does not start and offers "Repair", because Android's own screen looks the same as for a new version. If another app is in front, a notification asks once.
- Starting a body that has stopped needs no installation and is not asked about.

## Beside the official app: one awake, one asleep

A new body starts **asleep** next to an official app: no server, relay, trigger or agent, only a screen that offers to move in. Moving works the same way in both directions and is always started in the app that sleeps:

1. The sleeping app shows a 4-digit number and opens `HandOverActivity` in the other one. The user compares the numbers and agrees. While the agent is working this is refused.
2. The app in use packs its data and issues a ticket that only the other package can use, for 10 minutes.
3. The sleeping app fetches the data through `MoveProvider`, checks it, and unpacks it beside its own. Files exchanged in chats are streamed one by one; those it already has are skipped.
4. It asks the other app to `commit`. That app refuses if a chat, memory or chat file has changed since step 2. Otherwise it writes down that it is asleep, answers, and ends its process.
5. The sleeping app restarts, swaps the data in before anything reads it, and is now the one in use.

A move that is cut short before step 4 changes nothing. After it, the next start of the receiving app asks again, gets the same answer and completes the move. If there is no answer, it stays asleep. At no point do both act as this device.

Everything a snapshot holds moves along, including API keys, the `me.me` identity and the ADB key, plus the chat files. Triggers stay as they are. Android permissions belong to each app. They are taken over through ADB; without it they must be granted again. The giving app keeps its copy, so a move needs room for a second one.

Each app keeps `awake` or `asleep` and a number in `no_backup/move/turn`. The number grows with every change. If two apps ever both believe to be awake, the one with the lower number goes to sleep. An app can be woken with its older data only when the other one is gone, asleep, or (seen from the official app) does not answer or does not run. If the other one starts later after all, its number is lower and it goes to sleep.

## Who trusts whom

- The bootstrap serves only the package `jp.espresso3389.methings.body`, and only if it is signed with the device key.
- The body looks at the app that installed it. It sends 32 random bytes and accepts that app as its bootstrap only if the answer is signed with the key that signed the body itself. No bootstrap certificate is built in, so anyone can build their own bootstrap.
- For a move, the body accepts only an app with the official certificate. The official app cannot know the key of this phone, so it remembers the certificate of the body the user last agreed to, and does not listen to any other. A body with another certificate (made by a new bootstrap after the old one was uninstalled) has to be agreed to again, in the same screen.
- In the official app, whose package name is unchanged, the link to the bootstrap does not run.

## Link between the two

The body calls the provider `<bootstrap>.vault`:

| Call | Meaning |
| --- | --- |
| `prove` (`nonce`) | Returns `proof`: SHA256withECDSA over `me.things body link v1\n` followed by the nonce |
| `heartbeat` (`code`, `state`, `asleep`) | The body's own server answers with the real page (an answer from another app on the same port does not count), or the body is asleep and may end at any time |
| `trouble` (text, `code`) | This version cannot start, and why. Counts only during an update, and only the first report of a version |
| `adb` (`key`, `cert`) | The Wireless debugging pairing from Easy Setup. Turns on automatic updates and repairs, unless the user has turned them off |
| `inherited` | Permissions came along with a move. Only shown to the user |
| `refused` | Android did not let the body start in the background. The bootstrap asks the user to open it instead of offering a repair |
| `waking` | A sleeping body is about to start for real, and has to be rescued if that fails |
| open `deposit/<uuid>`, then `commit` | Hands over a snapshot, which is kept only if its SHA-256 matches |
| open `restore`, then `restored` | Takes a snapshot offered to exactly this version |
| `propose`, open `deposit/<uuid>`, then `propose` (`sha`, `note`, `tag`) | Asks whether builds are accepted, then hands one over. `auto` in the answer tells whether it is being installed at once |
| `answer`, then `answer` (id) | Fetches what became of the build that came with this `tag`, then confirms that it was passed on |
| `say` | Adds a line to the bootstrap's log |

After the heartbeat the body binds to `<bootstrap>.Guard` and hands over a binder. When the process dies, the bootstrap notices at once and starts the body again. If that fails twice, it installs the last working APK (see "When the user is asked"), first with the current data and then with up to three older snapshots. Snapshots from before the last move are not used, because the other app holds newer data.

Snapshots are made before every update and about once a day. The newest five and one for each of the last seven days are kept. They contain **everything the app stores on the Android side, including keys and tokens**, unencrypted, in the bootstrap's private storage. They are not the backup file described in [BACKUP.md](BACKUP.md) and never leave the device. Chats of the CLI agents and other files in Linux are not included.

## Limits

- Android may refuse to start the body in the background unless battery use is unrestricted for it. That setting belongs to each app and does not come along with a move. The body sets it through ADB, or asks for it. Without it, the body can stay stopped after a restart or a crash until you open it.
- Uninstalling the bootstrap deletes the key. The body keeps running but can no longer be updated. Save a backup file first.
- The bootstrap does not update itself. Build a newer one and install it over the old one. A build signed with another key cannot replace it.
- The body does not update itself. Its updates go through the bootstrap.
- Automatic updates and repairs need Wireless debugging and Wi-Fi.
- `https://methings.org` links do not open the body, because Android checks them against the official package.
- Only an official release that contains `MoveProvider` can hand over its data. Debug builds with the official package name cannot, because their certificate differs.
- Going back needs an official app that understands the data of the newer version. Update the sleeping app first if it is older.
- A sleeping official app does not update itself.

## Build and install it yourself

There is no published APK, see [below](#why-there-is-no-published-apk). You need a phone with Android 14 or newer and an arm64 processor. The phone can do everything itself, and a computer works too.

1. Build the bootstrap and install it, in one of these ways:

   **On the phone.** Ask your agent in the official app: "Make me a me.things of my own." It runs the following commands, which you can also type in the terminal of me.things. They need the free storage and memory described [above](#where-the-body-comes-from).

   ```bash
   me apk self setup
   me apk self build --bootstrap
   me apk install ~/methings/android/bootstrap/build/outputs/apk/debug/bootstrap-debug.apk --launch
   ```

   **On a computer.** You need JDK 21 and the Android SDK (platform and build tools 36). Turn on USB debugging on the phone, connect it, and run:

   ```sh
   cd android
   ./gradlew :bootstrap:testDebugUnitTest :bootstrap:assembleDebug
   adb install -r bootstrap/build/outputs/apk/debug/bootstrap-debug.apk
   ```

2. Keep `~/.gradle/methings/debug.keystore`. The first build creates this key, and only a build signed with it can update the bootstrap you installed.

3. Open "me.things bootstrap" and press "Make it". It downloads the official release and signs it on the phone. Your own me.things has a green icon, the official one a black icon.

4. If you already use the official app, bring your data over. Your own me.things stays asleep until you do, because only one of the two can be active. Open it, press "Move everything here", and check that both apps show the same number. To go back, do the same from the official app.

5. Run Easy Setup in your own me.things. If you moved your data and had already completed Easy Setup in the official app, you can skip this step. Updates and repairs are automatic from now on, see [When the user is asked](#when-the-user-is-asked).

6. Ask your agent for a change, for example: "Make the send button in me.things bigger." The first time, it also sets up the build tools, which takes a while.

To install a me.things you changed on a computer, build it with `./gradlew :app:assembleDebug`, copy `app/build/outputs/apk/debug/app-debug.apk` to the phone, and choose it under "Details" > "Install an APK you built".

If Google Play Protect blocks your build, do not turn the protection off for it. It guards the whole phone, not only this app.

## Why there is no published APK

In December 2026 Google Play Protect blocked every release build we tried on Android 17, as an app that may install harmful apps without the user's permission. It offered no way to install it anyway. Asking before every install and leaving the code unshrunk did not change that. The debug build was installed on the same phone with the protection on. We do not know what makes the difference, and other phones may behave differently.

An app that installs other apps deserves that suspicion, so we do not try to get around the check. Most people should use the official me.things from [methings.org](https://methings.org/). The bootstrap is for people who want to build their own. The release process stays in place in case this changes, see [RELEASE.md](RELEASE.md#the-bootstrap).
