# Android Debloater

Settings, More (a tile until 1.80.0). Lists this device's Android apps with how safe removing them is, and disables, uninstalls, enables and restores them. No root. Built in 1.71 (2026-12-28).

Code: `app/src/main/java/me/phie/tawc/debloat/`. Catalog app: `app/src/main/assets/apps/android-debloater/`.

## Decided by the user

- An app of the catalog: what it needs (`adb`) isn't in every distro. The screen itself is TAWC's, in Kotlin.
- Disable is the main button for preinstalled apps, Uninstall the second.
- Apps the list calls dangerous get working buttons too, with a warning.
- TAWC switches Wireless debugging by itself, so that after the first pairing nothing is asked.

## What the user sees

- Settings opens it with the `adb` of a distro that has `/usr/bin/adb`, however it was installed, and says so when none has it. A device's apps are nothing of a distro's, so it isn't a tile any more (decided 2026-12-31); icons on Android's home screen keep working (`LauncherEntry.Builtin.DEBLOATER`, `listed = false`). It starts nothing in the distro, so ZeroTier's start gate doesn't apply; the distro lock does.
- The list needs no connection: PackageManager with `MATCH_UNINSTALLED_PACKAGES`, so removed preinstalled apps are in it. Filters, search over name, package and description, tick boxes for several at once.
- The first change asks to pair (below). Later ones take about 2 s to connect, then well under a second per app.
- Questions: none for disabling what is rated safe and for bringing back; a warning for everything else, the worst rating first, with every app named.
- Refused by Android: its reason is shown, and the other action offered (Samsung refuses to disable some apps that can be removed).
- `files/debloater/log.json` remembers what was turned off. An app in it that is on again (a system update brings them back) shows a banner: leave them or turn off again. "Bring everything back" undoes all of it.
- Never offered: TAWC, the current home app and keyboard, Settings, System UI, `android` and the shell (without it nothing could be undone).
- The user's own apps: without a pairing Android's uninstall dialog, with one the same way as the rest after TAWC's question.
- Uninstalling the tile forgets the pairing first, before the terminal asks whether to remove `adb`: afterwards nothing could reach Android's list.

## The connection

It also installs apps ([apk-install.md](apk-install.md)). `DebloatLink` runs `link.sh` in the distro: `adb` connects to this device's own Wireless debugging and starts `ShellHelper` from TAWC's APK with `app_process`, as the shell user. `ShellWire` is the line protocol between them.

- **Why a helper instead of `pm`**: Android 17 refuses `pm uninstall` for system apps unless root asks ("only root can delete system app for a particular user"). The check is only in the shell command; `IPackageInstaller.uninstall` with `DELETE_SYSTEM_APP` still takes it from the shell user (read in AOSP's android17-release; tested on Android 14 only). Disable, enable and restore go through `cmd package`.
- **Private server**: `ADB_SERVER_SOCKET=localfilesystem:...` in link.sh's own home (`/root/.local/state/tawc-debloater`). adb's usual port 5037 would let every app on the device use the connection.
- **Finding it**: `NsdManager` for `_adb-tls-connect._tcp` and `_adb-tls-pairing._tcp`, only services at this device's own addresses. Loopback is tried first; Android 17 may listen on the Wi-Fi's address only. After a restart of Wireless debugging Android goes on listing the old ports for minutes (`adb-X`, `adb-X (2)`), so each is tried once in turn (trying one until it answered cost 8 s).
- **Lifetime**: closed 4 s after the screen is left (Android freezes a TAWC with nothing to show after 10 s) and when it is finished. The end of link.sh's input ends the helper, adb and its server; the helper first finishes what it is at (`trap` in link.sh). A TAWC that was killed tidies up at its next start (`DebloatLink.tidyUp`).

## Pairing

`AdbSetup` is the dialog, shared by everything that needs the connection. Android shows the code in a dialog that closes when its page is left, so `PairingService` (foreground, `specialUse`) takes it in a notification. Android keeps a code valid after a wrong one, so the field stays for another try. After a success the helper brings TAWC's task back to the front, and what the user had asked for goes on.

- The key is per distro. Debian's adb doesn't say why pairing failed; link.sh adds the reason from the server's log.
- **The switch**: the first connection grants TAWC `WRITE_SECURE_SETTINGS`. With it TAWC turns `adb_wifi_enabled` on when it needs it and off again when the connection closes, never off when it was on before. On a Wi-Fi Android doesn't know for this yet, Android asks once and the screen says so.
- **Lasting**: Android drops a pairing unused for 7 days (`adb_allowed_connection_time`). TAWC sets it to 0 (never) if it was unset, says so in the setup dialog, and unsets it when no distro has a key any more.
- **Forget the pairing** (menu) deletes the key and has the helper take TAWC's entry off Android's list (`IAdbManager.unpairDevice` with the key's fingerprint). The permission stays: revoking it would end TAWC.
- Android 17 reports Developer options (and debugging over USB) as off to every app, but not `adb_wifi_enabled` (`@Readable(redactedValue)` in its `Settings.java`). So there the setup dialog only offers help with Developer options and doesn't insist (`developerOptions` is null).
- TAWC switches it off only after having seen it off and then on. Up to 1.71.8 a search that found nothing counted as "was off" on Android 17, which would have switched off what the user had on.
- Android switches Wireless debugging off by itself when Wi-Fi drops or changes access point. A change that meets a broken connection connects once more.
- Android 17's local network permission applies from targetSdk 37 on; TAWC has 36. Raising it needs `ACCESS_LOCAL_NETWORK` for the search.

While Wireless debugging is on, anything in the distro could use the key: programs there run as root of the distro and can read it. The setup dialog says so.

## Ratings

`uad_lists.json` of Universal Android Debloater Next Generation (GPL-3.0, credited in the screen's About), fetched from GitHub when the screen opens and the copy is older than a week, never shipped. About 5400 packages; without it everything is "Not rated". `DebloatList` reads the removal class, the description and `neededBy`.

## Tested

Tablet, Android 14, Debian, 2026-12-28: everything above except what follows. TAWC switching Wireless debugging itself, by a script on the tablet as it cuts adb: on and the app changed about 3 s after the tap, off 5 s after leaving, and after a force-stop in between off within a second of the next start. `com.android.egg` and `com.android.dreams.basic` hold no data and are safe to try with. Arch's adb 37 and Ubuntu's 34 only in containers, up to a refused connection. Not tested: a device whose Developer options are off.

S23, Android 17, One UI 9, 2026-12-28 (1.71.9 to 1.71.11): pairing, a wrong code first, disable, uninstall, restore, bring everything back, reconnecting without pairing (under 2 s, loopback answers), forgetting the pairing, uninstalling the tile; Wireless debugging stayed on as it was on before. Not tested: a Samsung app that refuses to be disabled, TAWC switching Wireless debugging itself there.

## Traps

- One UI opens Developer options, not the page of Wireless debugging: its row is at the bottom edge of the screen, next to a switch.
- The pairing notification needs a group of its own (`setGroup`): Android 17 folds notifications without one together, and the code field is then two unfoldings away. One is needed on One UI anyway.
- An activity whose first field is a search box gets the keyboard opened by Android on large screens (`SHOW_AUTO_EDITOR_FORWARD_NAV`), and it stayed up over Android's page, on the pairing row. Hence `stateAlwaysHidden` and `hideKeyboard`.
- `WirelessDebugging.Search.close` interrupts its worker: everything there must survive an InterruptedException (it crashed TAWC once).
- Android invents a label from the class name for apps without one; the package name is shown instead.
