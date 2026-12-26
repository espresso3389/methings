# Backup and restore

Settings → Storage → **Make or restore a backup** saves the app's data to one encrypted file and puts it back on
the same or another device. The screen is native: the passphrase never passes through the WebView, the local
HTTP server or the agent.

## What is included

Everything under `files/` and `shared_prefs/`, so new stores are covered without extra work, except:

| | Handling |
|---|---|
| Logs, the active run marker, WebView's own preferences | not saved |
| ADB key and state, Linux/CLI state, local access token | not saved; the restoring device keeps its own |
| `me.me` handle, pairings and relay keys | saved; restored only if the user chooses to take them over |
| Triggers | restored switched off |
| Photos, videos, recordings and other files exchanged in chats (`no_backup/shared_files`) | not included; they can be large. They survive "Clear cache" |
| Files inside Linux (`~/apps`, `~/workspace`, CLI logins and histories) | not included |

A chat restored without its CLI history continues as a new CLI session with a recap of the latest turns.

A new store that must not leave the device, or must not be active on two devices, has to be added to
`DEVICE_ONLY` or `IDENTITY` in `DataBackup.kt`.

## File format

`BackupFile.kt`: a ZIP inside PBKDF2-HMAC-SHA256 (600,000 iterations) and AES-256-GCM in 256 KB chunks.
Chunk number and end marker are part of each nonce, so missing, reordered or cut-off chunks are refused.
The ZIP starts with `BACKUP.json` and ends with `MANIFEST`, the SHA-256 of every file.

## Restoring

1. The file is decrypted and checked into `restore.new`. The current data is not touched.
2. After confirmation the app restarts. `MethingsApp.onCreate` swaps the data before anything reads it.
   Each step can be repeated, so a restore that was cut short is completed at the next start.
3. The replaced data stays in `restore.old` for 7 days. "Undo the last restore" uses the same swap.
