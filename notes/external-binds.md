# External storage binds

Per-install binds of host directories into the rootfs, so users can
keep selected rootfs data outside app-private storage — surviving
uninstall and visible to other Android apps. Example: shared storage
(`/storage/emulated/0`) bound at `/home/android`.

Tawcroot-only: the bind list rides the same `-b src:dst` table as the
built-in system/share binds (path rewrites, not kernel mounts — so
uninstall's recursive delete never traverses into a bind source). That
invariant — not the wipe engine — is what protects Android-side data
on OS-level uninstall, where no app code runs. At in-app wipe time,
[RootfsCleaner]'s uniform mount gate (refuse to delete while any mount
sits under the install dir) is the backstop if the invariant is ever
broken (e.g. external binds wired into chroot's real mounts). The
chroot debug method uses real mounts and deliberately does not get
these binds until its uninstall interaction is reviewed; proot doesn't
need them for any dev-loop purpose.

## Permission model

Direct path access to shared storage needs `MANAGE_EXTERNAL_STORAGE`
("all files access", Android 11+), granted by the user via a system
settings toggle. Two independent runtime gates in
`install/AllFilesAccess.kt`:

- `declared(context)` — the permission is in the APK manifest at all.
  `-PtawcAllFilesAccess=false` strips it at build time via the
  build-type manifest overlay `app/src/overlays/no-all-files-access/`
  (Google Play treats the permission as sensitive and only allows
  qualifying core use cases; sideload/F-Droid builds keep it). All
  binds UI hides itself when false; nothing else changes, so the same
  code ships both ways.
- `granted()` — `Environment.isExternalStorageManager()`. The
  manage-binds screen deep-links to the settings toggle
  (`openSettings`).

SAF was rejected as an alternative: a `content://` tree URI has no
filesystem path tawcroot could bind; faking one would mean a multi-week
broker-backed VFS with poor POSIX fidelity.

## Data model

`Installation.externalBinds` — a list of `ExternalBind(hostPath,
guestPath, readOnly)` persisted in `metadata.json` (absent on legacy
records = empty). Entries carry `"kind": "path"`; unknown kinds are
skipped on parse so future bind sources stay forward-compatible (ditto
unknown keys, e.g. the retired `label`).

`readOnly` (JSON `"readOnly"`, absent = false so legacy records stay
writable) makes guest writes/deletes into the bind fail with `EROFS`
via tawcroot's `-b src:dst:ro` (notes/tawcroot/path-translation.md
§"Read-only binds"). The `:ro` suffix is appended only at argv-emit
time in `TawcrootMethod.bindSpecs`, never stored in the paths — the
validator's `:` rejection stays load-bearing. There is no global
default: RO-ness is per-bind (the `/ → /android` suggestion defaults
RO, the save-into-storage binds RW) and user-toggleable. It is the
first per-bind permission; if Landlock-style flags grow
(plans/tawcroot-landlock.md), widen to a flags field — parse already
tolerates new keys.

`ExternalBind.validationError()` is the shared structural validator
(absolute paths, no `..`, no `:` — a colon would split the `-b src:dst`
argv pair — and guest ≠ `/`). Every accepting surface runs it: the
manage-binds dialog, `InstallationService.startInstall`, and the spawn
path.

## Spawn path

`TawcrootMethod` resolves the install id from the rootfs path
(`<distros>/<id>/rootfs`) and loads the bind list from metadata on
every spawn — so the broker's RUNINSIDE, RunCommandOp, the in-app
terminal, and the install pipeline's own in-rootfs steps all pick up
binds without threading `Installation` through their call chains.
External binds append after all built-in binds; tawcroot's longest-
dst-prefix lookup (first-added wins ties) means they can't shadow the
system/share set. Guest target dirs are pre-created in `prepareSpawn`.

Fail closed: a structurally invalid bind, a missing host dir, or a
shared-storage bind (`/storage/...`, `/sdcard/...`) without the
all-files grant throws `IOException` with an actionable message instead
of spawning. Never substitute an empty app-private dir — a session
"writing to shared storage" that actually lands app-private would be
data loss at uninstall.

## Install-time binds

No binds exist by default. Binds configured on the install form are
persisted in the initial metadata write, so they're live during the
installation process and first boot. `InstallationService.startInstall`
takes an optional JSON list (`externalBinds` intent extra / broker
`--arg`): an explicit list is honoured as-is; absent means none. The
install form warns (grant / install anyway) when the pending binds need
a grant that's missing, since the fail-closed error would otherwise hit
mid-install.

## Export / import

Binds travel with an exported distro (in its `metadata.json`), but their **contents never do**: the exporter walks the host install dir without following anything, and a bind is only a per-spawn path rewrite. What it archives of a bound folder is the distro's own folder below: normally empty, otherwise the files in it ("Files below a bind"). On import into a build without all-files access declared, shared-storage binds are dropped (that build could never launch them and has no binds UI); otherwise they're kept even when they would currently fail closed, and the import form warns. See notes/installation.md "Export / import".

## Changing binds: the distro is closed first

A bind counts from the next spawn: what already runs keeps the binds it started with, TAWC's own helpers (session bus, audio stack, gvfsd) included. A program that runs on writes into the distro's own folder of that name, which is out of sight as soon as it is restarted. So `ManageBindsActivity` changes nothing while something runs in the distro (1.72.0): Add, Edit, Remove, a suggestion's Add and the dialog's Save all go through `WhenClosed`. Remote folders ([remote-folders.md](remote-folders.md)) are binds too and do the same.

- Something of the user's runs: "Close <distro>?" lists it by name (`DistroClose.running`: windows, terminals, Syncthing, Remote access, other programs) and offers "Close all" ([session-service.md](session-service.md) "Exit"). Cancel changes nothing.
- Only TAWC's helpers run: they are closed without a question.
- The distro is marked in `DistroBusy` from there to the metadata write, so nothing starts in between with the old binds.
- The install form's list (no distro yet) asks nothing.

## Files below a bind

The distro's own folder still exists below a bind. Files in it can't be seen or deleted from inside the distro, and take space. `BindShadow` counts them (follows no links, leaves out folders other binds cover and Syncthing's `.stfolder`):

- Each bind's card says how many files and how much lie below it, and distro info has a "Hidden by binds" row, only when there are any.
- Adding or moving a bind over a folder with files asks first, with their number and size. Nothing is moved or deleted by TAWC: removing the bind shows them again.
- Syncthing (a `.stfolder` in the folder) gets a warning of its own, both when a bind would cover its folder and when one it syncs through is removed. After a restart it finds another folder in place of its own (lab, 2.2.0, 2026-12-28): without a `.stfolder` there it stops with "folder marker missing" and nothing is lost; with one, for example from a Syncthing app on Android, every file missing there counts as deleted and is deleted on the other devices too.

Seen on the S23 (2026-12-21 to 28): Syncthing's first sync had written 37.7 GB into four folders of the distro whose binds only counted later. The size in distro info was the only sign.

## File managers

`UserDirs.apply` (from `TawcrootMethod.prepareSpawn`, after the bind targets are made, so on every spawn; 1.40.0) makes folders show in Files (Nautilus) and GTK file dialogs:

- `~/.config/user-dirs.dirs` gets `XDG_<NAME>_DIR="$HOME/<Name>"` for each of Documents, Downloads, Music, Pictures and Videos that exists in `/root`, bound or not. GLib reads it for `g_get_user_special_dir`; without it they are all unset, because nothing runs `xdg-user-dirs-update` here (it belongs to a desktop session; Debian's Nautilus pulls in `xdg-user-dirs` but it never runs).
- `~/.config/gtk-3.0/bookmarks` (GTK 4 reads the same file) lists those folders, which the sidebars only show when bookmarked, then every other bind by guest path: shared storage labeled "Android storage", `/` "Android", the rest by folder name.
- Folders that don't exist are left out. Only what TAWC added is removed later (`/etc/tawc/user-dirs` and `/etc/tawc/bookmarks` record it): the user's own lines stay, a key TAWC added goes when its folder is gone, a bookmark when its bind is removed, and a bookmark the user removed in Files is not added again.
- Not covered: Qt/KDE file dialogs (`~/.local/share/user-places.xbel`).
- Checked on the tablet (1.40.0, 2026-12-20, Nautilus 51 on Debian sid): with `~/Downloads`, a new `~/Documents` and the `/android` bind, Files' sidebar showed Downloads and Documents with their own icons and "Android", no duplicates; after removing the bind and the folder, the next spawn dropped both, and Downloads stayed.

## UI

- `ManageBindsActivity` — add/edit/remove. Read-only binds show a
  "Read-only" badge on their card; the flag is edited only via the
  add/edit dialog's checkbox. `AllFilesAccess.
  commonDirBinds()` is the suggested set: `/android` ⇐ `/` (the Android
  root; much of it unreadable to the app uid — expected; read-only by
  default, it's browse-only), `/home/android` ⇐ shared storage, and the
  shared-storage folders with
  a standard name on both sides (Download→`/root/Downloads`, Documents,
  Pictures, Music, Movies→`/root/Videos`, plus non-XDG DCIM; all
  writable by default — they exist to be saved into). Unbound
  common dirs (matched by guest path, skipping host dirs that
  verifiably don't exist) render below the active binds as suggestion
  cards with a one-tap accent Add that carries the suggestion's
  default RO-ness (flagged on the card). A typed guest path may start
  with `~`/`~/`; the save handler expands it to `RootfsEnv.GUEST_HOME`
  (`/root`) so persisted binds stay absolute. Two modes: editing an
  existing install's metadata (from the distro's page, "Android folders", gated to
  READY/FAILED so edits don't race the service's metadata writes;
  FAILED included because editing binds is how a user recovers a
  fail-closed slot), or round-tripping a JSON list via activity result
  (from the page that installs a distro). Shows a grant notice with a
  settings deep link whenever the all-files grant is missing.
  The list scrolls between the intro text and a bottom-anchored "Add
  bind" button (weighted `ScrollView`, so they never overlap — every
  card can be scrolled fully clear of the button). The scroll view has
  a vertical fading edge: without it a card clipped at the viewport's
  bottom edge sits flush against the solid button and reads as hidden
  *behind* it — twice misfiled as a layout bug.
- `DirectoryPickerActivity` — minimal in-app browser over real paths
  for picking host dirs (deliberately not SAF; see above). Host paths
  can also be typed, which matters when the grant isn't given yet and
  the picker can't list shared storage.

## Testing

- Unit: `app/src/test/.../InstallationExternalBindsTest.kt` (metadata
  parse/round-trip/validator, `readOnly` defaults) and
  `TawcrootBindSpecsTest.kt` (RO external binds emit `:ro`, writable
  stay 2-field), `./gradlew :app:testDebugUnitTest`.
- Integration: **deliberate coverage gap.** There used to be a full
  lifecycle test (`tests/integration/tests/external_binds.rs`, deleted
  2026-07) covering invalid-binds reject, metadata edits taking effect
  on the next spawn, both-direction shared-storage round-trip,
  revoked-grant fail-closed, and contents surviving uninstall. It was
  removed on purpose: it performed a real multi-GB distro install
  through the dev cache proxy and flipped the persistent
  MANAGE_EXTERNAL_STORAGE appop (`appops set --uid me.phie.tawc ...`),
  which broke the app for later tests/sessions whenever it died
  mid-run. Policy now: integration tests must not install distros, hit
  the cache proxy, or mutate persistent app/device state. If bind
  coverage is wanted again, it needs a design that spawns into a
  fabricated (KB-scale) slot and injects the grant state without
  appops. To exercise this manually: install a disposable slot with
  binds, run the shared-storage round-trip from the old test by hand,
  and flip the grant in Android settings.
