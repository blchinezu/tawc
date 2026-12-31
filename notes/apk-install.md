# Installing Android apps, and TAWC's own updates

TAWC installs APKs over adb, to this device itself, so that Google's developer verification (2027) doesn't apply to them and Play Protect doesn't scan them. It also tells when there is a newer TAWC and installs it the same way. Built in 2.1.2 (2026-12-31). Code: `app/src/main/java/me/phie/tawc/apk/`, `update/`, and the connection of the [debloater](debloater.md).

## Why adb

- From 2027 Android refuses to install or update apps of developers who didn't register with Google. What adb installs is exempt: a `PackageInstaller` session made by the shell user skips the verifier (`PackageInstallerSession.shouldUseVerificationService`, read in android17-qpr2; the flag `verification_service_adb` could change that). Google's other way is its "advanced flow", set up once in Developer options.
- Shizuku would be the same thing with a second app; it only adds installing without Wi-Fi. Not used.
- Without Wi-Fi there is no Wireless debugging. Then the dialog offers Android's own installer.

## Decided by the user

- TAWC always asks first. Nothing in a distro and no other app can install silently.
- Google's check is skipped by default, the dialog says so and has the switch (`Settings.skipInstallCheck`).
- TAWC looks for an update when it is opened (`Settings.checkForUpdates`, on by default), but downloads nothing until the user taps Update.
- Mostly APKs, but `.xapk`, `.apks` and `.apkm` have to work as well.

## Ways in

All lead to `InstallApkActivity`, a sheet over whatever is in front.

- **Android's "Open with" and sharing**: the exported alias `.OpenApk`. Android asks which app to use: it caps the priority of its own installer's filter, as `VIEW` is a protected action (android14 and android17). `.xapk`, `.apks` and `.apkm` have no type in Android, so file managers may not offer TAWC for them; sharing works (`application/octet-stream`). Paths and TAWC's update count only when the intent names the activity itself, which isn't exported. `file://` addresses are refused: TAWC may read more than the sender.
- **Settings, More, "Install an APK"**: Android's file picker.
- **From a distro**: `ApkOpenerFiles` puts these into every distro: the desktop entry `me.phie.tawc.ApkInstaller` ("Android Installer", `NoDisplay`, so no tile) in `/usr/local/share/applications`; the type `application/x-android-app-bundle` for the bundles in `/usr/local/share/mime`; and `/usr/lib/tawc/open-apk`. `FileDefaults` makes it the default for both types. GLib's programs call it on the session bus (`DBusActivatable`, `org.freedesktop.Application.Open`), everything else runs `open-apk`, which uses `dbus-send`. `ApkOpener` answers there and finds the file through the distro's folders (`GuestPaths`). It doesn't use `ando`, so it works with Android commands off.
- `mime.cache` in the assets is made with `update-mime-database` from `tawc-android-bundles.xml`: GLib reads only such indexes once one exists. After a change of the XML make it again. It is left alone when somebody else's types are in that folder too.

## An install

`InstallJob` does it, one per file, and goes on when the sheet is closed; a toast then tells how it ended. It holds TAWC in the foreground meanwhile.

1. **Copy** into `cache/apk-install/<n>`: what was asked about is what gets installed, even if the original changes.
2. **Read** (`ApkFile`): an APK as it is, or a bundle. In a bundle only the parts' own manifests count (`ManifestHead`, as Android has no public way to read a split's), not the names of files: stores name them differently. Chosen: the base, all features, the first of the device's processors there are parts for, the next larger screen density, the device's languages and English, and whatever kind TAWC doesn't know. Google's own tool puts variants for several Android versions into one `.apks`: the one for all versions is the one with the shortest name.
3. **Ask** (`InstallView`): name, icon, versions, what is wrong (another signer, older than the installed one: Android would refuse, so it offers to uninstall the old one), what is running when it is TAWC.
4. **Install** with the `adb` of a distro: a paired one before others, then one that isn't locked. `DebloatLink.install` streams the parts through `link.sh` to `ShellHelper`: a line with the size, then the bytes. The helper runs `cmd package install-create`, `install-write` and `install-commit`.
5. Extra files of games (OBB in `.xapk`) go to `Android/obb/<package>` through the helper once the app is there. That is the one place TAWC writes outside its own folder, on the user's order.

Or **Android's installer**: a session of TAWC's own with the same parts, which Android asks about once more. Without the extra files.

## Google's check

Play Protect looks at adb's installs unless `verifier_verify_adb_installs` (global setting) is 0; unset means it does. The helper turns it off right before the commit and back to what it was right after. It is only about the install: Play Protect's own regular scan of what is installed can't be kept from an app, and may still name one later. If TAWC ends in between, the helper puts it back when its input ends, and `DebloatLink` remembers the old value (`check_was`) for the next connection or start.

## TAWC installs TAWC

Android ends TAWC when it replaces it, with everything in it. Programs are asked to end first (`DistroClose.endPrograms`) and get up to 5 s. The helper isn't TAWC's process: `trap '' HUP PIPE` in `link.sh` keeps it going when the connection dies, so it still puts the check back and opens TAWC again. The new TAWC switches Wireless debugging off if the old one had switched it on, and says which version it is. After Android's installer nothing opens it, so the dialog doesn't promise that.

## Updates

`Updates` asks GitHub's API for the latest release when TAWC's home opens: once per process, again after 12 h. It sends the last answer's ETag, so an unchanged answer costs nothing. The answer is kept, so the card on Apps stays without a network. "Not this version" hides it until the next one; About still has it. Only release builds (`me.phie.tawc`) ask.

The release needs a tag `vX.Y.Z` and one APK (its number is compared with the start of `VERSION_NAME`, which goes on with the feature's name); the list in its notes is what the card shows. The download is checked against GitHub's SHA-256, and must be TAWC with TAWC's signature.

## Tested

Unit tests: the parts of bundles, manifests, the release JSON, the bus service, and `ShellHelperTest`, which runs the helper as a process with a script in place of Android's `cmd`. On a PC: bundles made with Google's `bundletool`, opening files through GLib and `open-apk`. **Not on a device yet**: everything that needs Android's side, so the install over adb, Google's check, "Open with", TAWC replacing itself, extra files, Android's installer.
