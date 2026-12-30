# KeePassXC: fingerprint and Auto-Type

TAWC can keep the passwords of KeePassXC's databases and hand them over after a fingerprint, or after TAWC's lock password on a device without a fingerprint reader. Since 1.76.0. For KeePassXC only (`me.phie.tawc.keepass`), off until the user saves a password: in its tile's editor, "Open with fingerprint" or "Open with the lock password".

## What the user sees

- **Setup** (`KeePassActivity`): the databases KeePassXC remembers, with their key files. The password is typed for each one wanted, and checked before it is saved. An empty one is fine with a key file.
- **Opening**: one answer opens all databases with a saved password. TAWC asks when the tile starts KeePassXC, and when its window comes on the screen showing a locked database that has a saved password.
- **Not asked**: when a database is locked while the user looks at it, only the next time it comes on the screen. But KeePassXC pauses in the background and catches up with its own lock timer right after it is back, so a lock within 5 s after coming back does ask (`AskOnce`).
- **Doing without**: "Type password" or a cancel leaves KeePassXC's own page. It asks once per time on the screen.
- **With a locked distro or tile** one answer does both (`DistroLock.authenticate`, `databasesOf`): the unlocked passwords wait up to 60 s for the window (`KeePassUnlock.hold`), or until TAWC leaves the foreground. "Other ways" goes to the usual prompt with the PIN, which opens the lock but no databases, and then the window doesn't ask again.

## How KeePassXC opens them

`openDatabase(file, password, key file)` at `org.keepassxc.KeePassXC.MainWindow`, `/keepassxc` on the distro's session bus. Tried in containers with 2.7.6 (Ubuntu 24.04) and 2.8.0 (Debian sid; Arch has the same version, not tried):

- It unlocks the locked tab of that file or adds one, and brings it to the front. An open one stays as it is, also with a wrong password.
- It answers when it is done, but not how it went. The window's title does: `name [Locked] - KeePassXC`. The word is translated, so `KeePassXc.WORDS` has those of both versions, compared with their translation files.
- It takes calls as soon as its name is on the bus. TAWC waits up to 30 s for that, sends one database after another, and the one in front last.
- `gdbus call` changes quotes and backslashes in arguments: try odd passwords with `dbus-send`.

What it remembers is in `~/.local/state/keepassxc/keepassxc.ini` (2.8) or `~/.cache/keepassxc/keepassxc.ini` (2.7), read by `QtIni`: `LastDatabases`, `LastOpenedDatabases`, and `LastKeyFiles`, a serialized `QVariantHash`.

Whether a password fits is asked of `keepassxc-cli ls -q`, which comes with KeePassXC, with the password on stdin (`KeePassCheck`): 0 is right, 1 is wrong. Without the tool or an answer it is saved unchecked, and the screen says so.

**Any character:** a password is never part of a command. It goes as UTF-8 over stdin and the bus. Tried through TAWC's vault, check command and bus client into both versions, with 132 passwords: every printable ASCII character at the start, in the middle and at the end, random ones up to 32,767 characters, accents, emoji, and text that looks like shell, HTML, printf or Qt escapes, also in file names.

**Pasting:** TAWC's password fields (`PasswordEdit`) take plain text only. Android's own paste prefers the clipboard's HTML, which merges blanks and can add line breaks.

**Long passwords:** the tool takes any length; tried up to 40,000 characters. KeePassXC's own field ends at 32,767, so TAWC's does too: Android would silently cut a single line at 5000. **Line breaks** stay in what is pasted into KeePassXC's field, and the bus takes them, but the tool reads one line only. Such a password is tried without the breaks at its end, else saved unchecked, and when opening only the window's title tells whether it fits.

KeePassXC 2.8's own Quick Unlock on Linux doesn't fit: it needs polkit on a system bus and the kernel's keyring, whose calls Android's filter blocks, and it forgets the key when KeePassXC closes.

## How they are kept

`<distros>/<id>/keepassxc.json` (`KeePassVault`, `KeePassStore`), beside the rootfs: not in exports, not in sync, deleted with the distro. A random key encrypts each password (AES-256-GCM, bound to the database's path and key file), and that key is encrypted again:

- **Fingerprint**, wherever Android has one set up (`BIOMETRIC_STRONG`): with a key in Android's keystore that works once per fingerprint, never for the PIN, and that Android drops when fingerprints are added or removed (`FingerprintKey`). It is made in the app and imported for decrypting only, so the first password is saved without a prompt.
- **Lock password** elsewhere ([distro-lock.md](distro-lock.md)): with a key made from it by PBKDF2-HMAC-SHA256, 600,000 rounds, and with the device's keystore key, so the file alone is no use for guessing. It needs at least 8 characters for this; a shorter one is replaced first.

Which one is chosen with the first password and stays until the last one is removed.

## When a saved password stops working

- **The database has a new password**: KeePassXC stays locked, the check says no, and TAWC marks it (`refused`), says so and doesn't try it again until it is changed in the screen. No clear answer, or a file that isn't there, changes nothing.
- **Fingerprints changed**: all saved ones are gone (`Lost.FINGERPRINTS`).
- **The lock password changed**: here, in Settings, they move to the new one (`passwordChanged`). Changed on another device, they are gone on this one (`Lost.PASSWORD`), as TAWC never sees the old and the new one together.
- **5 wrong lock passwords in a row** (`WrongTries`): those saved behind it are deleted in all distros (`Lost.TRIES`). It counts every place that asks for the lock password, is on disk before the answer is known, and starts anew with a right one. The databases themselves are not touched.

The screen says which it was. A temporary error of Android's keystore deletes nothing.

## Auto-Type

Since 1.77.0, with KeePassXC 2.8 or newer (Debian sid, Arch). 2.7 has no Auto-Type on Wayland, so Ubuntu 24.04's doesn't. The portals behind it, and where the keys go: [shortcuts.md](shortcuts.md).

- **Setup**: KeePassXC, Settings, General, Auto-Type tab, the "Configure" button at "Global Auto-Type shortcut". TAWC's dialog takes the keys. The first time it types, TAWC asks whether it may.
- **Use**: the combination in any window of the same distro opens KeePassXC's popup, which types the chosen entry into that window. KeePassXC's own "Perform Auto-Type" button types into the window used before.
- **Before the popup** (`KeePassAutoType`): the lock of the distro or tile, then the fingerprint or lock password if KeePassXC shows a locked database whose password is saved. "Type password" leaves it to KeePassXC, which asks in a popup of its own. A cancel ends it.
- **If KeePassXC isn't running** it is started as from its tile. Its window shows meanwhile, and once a database is open the first window comes back and the popup opens. Going to another window, or 5 s back in the first one, ends the wait.
- **If it was uninstalled**, the next press removes its keys, and says so.

From its source (2.8.0): it ignores the shortcut while one of its own windows has the focus; once its button was used, whatever came of it, it lists and binds its shortcut at each start, which TAWC answers without a dialog, and the button calls `ConfigureShortcuts` instead of `BindShortcuts`; it checks before each key that none of its windows is active; and at an error it stops without releasing the modifiers.

## Not covered

While KeePassXC is open, everything in its distro runs as the same user, so other programs there could read its memory or listen on the session bus. That is so without this as well.
