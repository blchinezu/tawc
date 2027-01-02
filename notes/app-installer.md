# App installer

The catalog (Apps, "+", Program; or "Install programs" on a distro's page) installs curated desktop apps into a distro by running guest-side shell scripts in a terminal. Its old name in these notes and in the code is "Install apps". This file covers the guest side (scripts, metadata, icons), the Android side (picker, run) and the test harness.

## Guest side

### Layout

```
app/src/main/assets/apps/
  run.sh            runner
  uninstall.sh      uninstaller (a home tile's long-press Uninstall)
  _lib/common.sh    shared helpers, sourced by run.sh
  <id>/app.json     metadata
  <id>/icon.png     256x256 PNG, transparent background
  <id>/debian.sh    install script for the apt family (Debian sid, Ubuntu 24.04)
  <id>/arch.sh      install script for the pacman family (Arch Linux ARM, Arch x86_64, Manjaro ARM)
  <id>/remove.sh    removes what the scripts installed outside the package manager (with `desktop` in app.json)
  <id>/cleanup.sh   run after every uninstall: drops TAWC's additions once the app is gone
  <id>/*.sh         optional part both scripts source
  _<name>/          shared by several apps (not an app: no app.json); its cleanup.sh runs after every uninstall too
```

The app copies the tree to `/usr/share/tawc/apps/` in the guest and runs `bash /usr/share/tawc/apps/run.sh <debian|arch> <id>...` as (fake) root in a terminal tab, with the ids in install order (needs first).

### app.json

One key per line, because run.sh reads `name` with sed (no jq in the guest) and the harness edits `size` with sed:

```json
{
  "name": "Firefox",
  "description": "Web browser by Mozilla",
  "category": "browsers",
  "needs": ["extra-fonts"],
  "installed": {"debian": ["/usr/bin/firefox"], "arch": ["/usr/bin/firefox"]},
  "size": {"debian": 390, "arch": 920}
}
```

- `name`: what users call the app. `description`: one short plain line, under about 45 characters.
- `category`: one of `browsers`, `office`, `media`, `internet`, `utilities`, `fonts`.
- `tag` (optional): short label next to the name (`Alpha`, `Proprietary`).
- `needs` (optional): ids installed first.
- `installed`: per family, guest paths; the app counts as installed if any exists (lstat, so a symlink is fine). Pick paths the install surely creates and that are specific to it.
- `desktop` (optional): guest paths of desktop files the scripts write themselves (not a package's), whose Uninstall runs `remove.sh` (Zen).
- `size`: per family, MB on disk added by installing the app plus its needs on a fresh base install, rounded up to the next 10. Measured by the harness, never guessed.
- `skip` (optional): distro keys (`Distro.key`) the family script can't serve, so the app isn't offered there. Chromium and Papers have `["ubuntu"]`: noble has no `chromium` package (only the snap stub `chromium-browser`) and no Papers (GNOME 47+).
- A family is supported only if `<family>.sh` exists and `installed` names that family.

### run.sh flow

1. Prints `Installing: A, B`.
2. Family prelude, once. Debian: waits while an apt/dpkg process runs, `dpkg --configure -a` (repairs an interrupted run), `apt update`. Then installs `file` and `xdg-utils` if missing (base packages since 1.27.3 and 1.27.4), which `xdg-open` needs. Arch: waits while pacman runs, removes a stale `/var/lib/pacman/db.lck`, `pacman -Syu --noconfirm`, then installs `xdg-utils` if missing. A failed prelude prints why and exits 1 with nothing installed.
3. With more than one id, `tawc_install_together` installs the packages of all of them in one go, so apt or pacman does its work around an install (reading its lists, triggers, hooks) once and not per app. It reads them from the scripts' `packages=(...)` line. When that fails (one app's package is gone, or a package would have to be removed), it says so and each script installs its own in step 4, where a failure hits only that app.
4. Per id: `==> [i/n] <name>`, then `<id>/<family>.sh` sourced in a subshell (cwd = the app dir) with `set -eE -o pipefail` and an ERR trap that names the failing script line (`zen/debian.sh line 3 failed (exit 1)`). A failure is recorded and the next app still runs.
5. Summary `Installed: A, B` and, if any failed, `Failed: C (see the output above)`. Exit 0 if all succeeded, else 1.

apt commands carry `-o DPkg::Lock::Timeout=600`, so they wait for the dpkg lock rather than fail.

### Prompt policy

Only questions that need a decision reach the user; tapping Install already confirmed the rest.

- Debian `tawc_apt_install` runs `apt install -y --no-remove`: apt itself refuses, before downloading or changing anything, when the install would remove a package. Only after a failure it simulates (`apt-get -s install`); if that removes anything (`Remv` lines), it runs `apt install` without `-y` so the user reads the list and answers, otherwise apt's own error and exit status stand. Until 1.49.0 every install simulated first, one more start of apt (seconds). `apt`, not apt-get, for the progress bars. `DEBIAN_FRONTEND` is left alone, so debconf questions and dpkg conffile prompts still reach the terminal (Teletype frontend: the base has no whiptail).
- Arch `tawc_pacman_install` is `pacman -S --needed --noconfirm`. pacman cannot skip only its Proceed question, so a conflict aborts that app with pacman's own message.

### Unattended runs

[sync.md](sync.md) runs the same scripts with nobody to answer. `TAWC_REPORT` names a file the scripts add lines to and TAWC reads meanwhile; `_lib/common.sh` lists them. With it set, downloads come first (`stage download`, may be cut off) and then the installing (`stage install`, may not), debconf doesn't ask, and changed config files stay. `<report>.stop` ends a run before the next app.

- An id `pkg:NAME` is a package of the distro instead of an app; it ends up as asked for, not as a dependency.
- An install that would remove packages is reported (`removes`) and not done, unless `TAWC_REMOVE_OK` is set. An uninstall that would take other wanted packages along likewise (`takes`, `TAWC_TAKE_ALONG`); `TAWC_GOING` names packages that go in the same run.
- `uninstall.sh ... part ID` takes only a LibreOffice app's icon, for Arch, where all of them are one package. An uninstalled app from outside the package manager is noted in `/var/log/tawc-apps.log`.
- `sync.sh` tells the download size and reads and adds pacman's repository keys.

### Helpers (`_lib/common.sh`)

- `packages=(a b c)`: what an app's script installs from the distro's repos, on one line of its own, followed by `tawc_install "${packages[@]}"`; plain names, since run.sh reads the line with sed. `packages_debian=(...)` counts only where os-release says `debian` (Firefox, whose Ubuntu package is a snap stub). Without such a line an app is left out of the joint install: Sublime Text (its own repo comes first) and Easy Effects on Debian (it marks what it brought in as automatic).
- `tawc_install PKG...`: family install with the prompt policy above; leaves out what the joint install brought. `tawc_was_there REGEX`: whether a package existed before that one. `tawc_keep PKG` (Debian): marks a dependency of another app as wanted for its own sake, so it stays when that app is uninstalled (`libavcodec` for Zen, which came with VLC). `tawc_need PKG...`: install only the missing ones (tools a script needs, such as `curl xz-utils` on Debian).
- `tawc_apt_cache` (called once by run.sh, uninstall.sh and upkeep.sh): the Docker images' `/etc/apt/apt.conf.d/docker-clean` turns apt's package cache off, so each start of apt parses all package lists again (Debian sid on the Lenovo tablet: 3.4 s against 2.35 s with it). It adds `Dir::Cache::srcpkgcache=/tmp/tawc-apt.<pid>/srcpkgcache.bin` to `TAWC_APT_OPTS`, which every apt call in the scripts passes; removed at exit, also after Ctrl+C or a closed tab, and one left by a killed script goes with the next run (or `RootfsTmpSweeper`). Not used with less than 500 MB free, because apt fails when it can't write the file, also when it only removes something. Only this file and not `pkgcache.bin`: 53 MB instead of 106, and it stays valid when dpkg's status changes. Plain `apt` in a terminal keeps the image's setting: a lasting cache would take that space in every distro and be written anew after each `apt update`, for about 1 s per start.
- `tawc_pkg_installed`, `tawc_pkg_version` (upstream version without epoch or revision).
- `tawc_arch` (`aarch64`/`x86_64`, for downloads and pacman repos), `tawc_debarch` (`arm64`/`amd64`), `tawc_os_id` (os-release `ID`, e.g. `ubuntu`, for the few steps that differ within a family).
- `tawc_download URL DEST`, `tawc_install_tarball URL DIR` (one top-level dir, replaces DIR), `tawc_write_file PATH [MODE] <<EOF`.
- `tawc_allow_root NAME BINARY FROM TO`: for apps that exit when a libc call says the user is root (TAWC's Linux user always is). Renames the import FROM to the same-length TO in BINARY's dynamic string table, in place, matching `\0FROM\0` so only the exact symbol changes; every call in that binary to FROM then calls TO, so check its other call sites first. Records `BINARY FROM TO` in `/etc/tawc/allow-root/NAME` (the app's `installed` path) and installs `/usr/local/sbin/tawc-allow-root`, which re-applies all records and runs after every dpkg run (`/etc/apt/apt.conf.d/99tawc-allow-root`, `DPkg::Post-Invoke`) or pacman transaction (`/etc/pacman.d/hooks/90-tawc-allow-root.hook`), since an upgrade restores the binary. Patching the real binary also covers D-Bus activation (`org.gnome.Nautilus.service`, `org.freedesktop.FileManager1.service`), which a wrapper on PATH would miss. Fails the app if FROM is still imported afterwards. The test harness's Debian rootfs clears `DPkg::Post-Invoke` (`zz-tawc-test-keep-debs`), so the apt hook only runs there with that file moved away.
- `tawc_apt_repo NAME KEY_URL SOURCES`: key to `/etc/apt/keyrings/NAME.asc`, deb822 file with a matching `Signed-By`, `apt update`.
- `tawc_pacman_repo NAME KEY_URL CONF`: `pacman-key --add` and `--lsign-key` (fingerprint read with `gpg --show-keys`), append the `[NAME]` section once, `pacman -Syu`.
- `tawc_err`, `tawc_note`, `tawc_die`.

All are safe to re-run, so an app whose install failed can be installed again.

### Ubuntu

Ubuntu 24.04 runs the `debian` scripts (`Distro.appFamily`), since everything they rely on is apt and dpkg. Checked against noble arm64 (main + universe, 2026-12-19), every package the Debian scripts name exists except Chromium's and Papers' (`skip`, above). The differences:

- Firefox: Ubuntu's `firefox` is a snap stub that pre-depends on `snapd`, which TAWC pins out. On Ubuntu, `firefox/debian.sh` adds Mozilla's apt repo (`packages.mozilla.org`, arm64 and amd64) and pins `firefox*` from it at 1000, above Ubuntu's stub (whose epoch would otherwise win). Mozilla's package installs to `/usr/lib/firefox` with `/usr/bin/firefox`, like Debian's, so `installed` is unchanged, and it ships OpenH264 on.
- KeePassXC (2.7) and VLC (3.0) are Qt 5 in noble, so the Qt 6 Wayland plugin and GTK theme the scripts add do nothing there (harmless). Audacity is 3.4 (no wrapper effect).
- `size` values are measured on Debian sid; the harness has no Ubuntu flavor yet.

### Per-app notes

- Debian GTK apps list `dconf-gsettings-backend` and Arch ones `dconf`, so settings are saved through the session bus. Both bases already have them today (Debian through pipewire-pulse); the scripts list them so a slimmer base cannot break that.
- Debian GTK 4 apps pull Mesa with LLVM through `libegl1`/`libgl1` (about 220 MB with libz3), although TAWC renders through libhybris. That is most of the size of each GNOME app on Debian.
- Qt 6 apps on Debian (KeePassXC, VLC, Audacity 4) get `qt6-gtk-platformtheme`, since TAWC sets `QT_QPA_PLATFORMTHEME=gtk3`; all but Audacity (which forces xcb) also get `qt6-wayland`, whose platform plugin Debian still splits out. On Arch, `qt6-base` (Qt 6.10+) already ships the Wayland platform plugin and `platformthemes/libqgtk3.so`, so nothing is added. VLC is Qt 6 on both distros now, and so is KeePassXC 2.8. VLC 3 runs on Xwayland all the same: its Qt module is built with X11 support, forces `-platform xcb`, and gives up without an X display (`modules/gui/qt/qt.cpp`, `HasX11`).
- Arch splits VLC into plugin packages: `vlc` brings the Qt UI and the base plugins; the script adds `vlc-plugin-ffmpeg` (most codecs), `vlc-plugin-freetype` and `vlc-plugin-ass` (subtitles).
- Zen: the official tarball in `/opt/zen` (self-updating, so it stays writable), `/usr/local/bin/zen` symlink, `/usr/local/share/applications/zen.desktop` named after its Wayland app id (`RemotingName=zen`) so windows get its icon. System libs it needs beyond the base (found with ldd): GTK 3 and libXcomposite, libXcursor, libXdamage, libXfixes, libXi, libXrandr. Zen loads libavcodec at run time, see "Browser codecs".
- Browser codecs (1.47.0): Firefox and Zen decode H.264 through the system's `libavcodec` (`dlopen`, versions listed in `libxul.so`). Debian's firefox only recommends it and TAWC installs without recommends; Zen is a tarball. Without it `MediaSource.isTypeSupported` says no to H.264 (AAC, VP9 and AV1 still play). `tawc_browser_codecs LIBXUL` (`_lib/common.sh`) installs the newest `libavcodecNN` that both the browser and apt have, or `ffmpeg` on Arch (its firefox depends on that already). H.264 in calls is separate: Cisco's OpenH264 plugin, which Zen has on by default and fetches within about 25 s of its first start.
- Easy Effects (1.47.0): 8.x is Qt Quick, and `/usr/local/bin/easyeffects` (`wrapper.sh`; `installed` names it) sets `QT_QUICK_BACKEND=software` unless zink is in use. Up to 1.51 it had to, because Qt Quick couldn't draw on libhybris (notes/wsi-layer.md "Qt Quick"); now it does because it is cheaper. With the window shown on the Lenovo tablet it takes 5% of a core in software and 32% on the GPU, where its meters redraw everything 120 times a second. On CPU graphics it took 28% against 400% with llvmpipe (x86_64 lab, spectrum moving). Same picture. The wrapper also adds `/usr/lib/*-linux-gnu/lv2` to `LV2_PATH` (Easy Effects' own list lacks Debian's arm64 folder, where Calf is), and removes a lock file when no Easy Effects runs: after a hard kill Qt can take it for a live one (the pid was reused, or Arch's `uninitialized` machine-id) and it would never start again. The effects are separate plugin packages, named in the scripts because Debian only recommends them; on Debian they are marked automatic so uninstalling takes them along (all but Zam). Arch Linux ARM has no `zam-plugins-lv2` (only the Maximizer needs it), and `arch.sh` repairs distros made before 1.47.0, whose `NoExtract` dropped `libgfortran.so` (notes/installation.md). Skipped on Ubuntu 24.04 (7.1, other packages). What it does to sound: notes/audio.md "Easy Effects".
- Nautilus and VLC refuse root: `nautilus-main.c` exits on `getuid () == 0` (renamed to `getpid`; its other `getuid` calls only name `.Trash-<uid>` folders on mounts and add "(You)" to the owner, `geteuid` calls are untouched), VLC's `bin/vlc.c` on `geteuid () == 0` (renamed to `getppid`, its only call). Nemo would have been the alternative for Files (`org.nemo.preferences treat-root-as-normal`); Thunar shows a permanent root warning bar.
- Files thumbnails: Nautilus makes them through gnome-desktop's thumbnail factory, which runs the thumbnailer (`glycin-thumbnailer`, from glycin's `/usr/share/thumbnailers/glycin-*.thumbnailer` on Debian and Arch) inside bwrap and has no fallback when bwrap can't make its namespaces (no user namespaces under TAWC), so every image failed. gnome-desktop skips bwrap inside Flatpak and when `SNAP_NAME` is set (`libgnome-desktop/gnome-desktop-thumbnail-script.c`, `script_exec_new`). `nautilus/thumbnails.sh` (sourced by both family scripts) installs `/usr/local/bin/nautilus`, which exports `SNAP_NAME=tawc` and execs `/usr/bin/nautilus`, plus copies of the package's `org.gnome.Nautilus.service` and `org.freedesktop.FileManager1.service` in `/usr/local/share/dbus-1/services` (first on the session bus's standard dirs) with `Exec=` pointed at the wrapper and a first line `# Installed by TAWC`, and clears gnome-desktop's failure marks (`/root/.cache/thumbnails/fail/gnome-thumbnail-factory`), which would otherwise stop old failures being tried again. glycin then falls back to unsandboxed loaders by itself (see Loupe). Apps started from Files inherit `SNAP_NAME`; Firefox reacts only to `SNAP_NAME=firefox`, Chromium only with `SNAP` set too, GLib and GTK not at all. `installed` names the wrapper, so a Files installed before 1.43.0 shows as not installed until installing it again, or upkeep by itself (since 1.49.13, see "Upkeep"), adds the fix. `nautilus/cleanup.sh` removes the wrapper and the marked copies once `/usr/bin/nautilus` is gone. Checked in Docker with namespaces blocked (default seccomp), calling `gnome_desktop_thumbnail_factory_generate_thumbnail` on Debian sid's library: "Child process exited with code 1" without `SNAP_NAME`, a 128 px thumbnail with it. On the tablet (1.43.2, Debian sid): Files showed generic icons for two PNG and two JPEG files, was offered again in Install apps, installed in seconds with nothing to download, and then showed thumbnails of all four.
- Sublime Text links `libGL.so.1` directly but neither package depends on a provider, so the scripts add `libgl1` / `libglvnd`. Its launcher forks a `--detached` child and exits 0 at once, so a child that dies prints nothing; run `/opt/sublime_text/sublime_text --detached` from a subshell (it calls `setsid`, which fails in a process group leader) to see its errors.
- Audacity: `/usr/local/bin/audacity` (before `/usr/bin` on PATH, written by `audacity/wrapper.sh`) lets Audacity 4 draw on the GPU, and in software only on Graphics "CPU", where it writes Audacity's own note `~/.local/share/Audacity/Audacity4/required_graphicsapi.dat` as `<version>|software|3`. Up to 1.60.5 it did that always (without it Audacity 4 crashed in Qt Quick's OpenGL setup up to 1.51). But in software **clips have no title and no waveform**, just one colour: Qt Quick's software drawing has no masks (`layer.effect`), and Audacity puts one over each clip. Found on the S23 on 2026-12-26; not Android 17's doing. On the GPU title and waveform show on the tablet (Mali), too. Price of the GPU with a project open and nothing playing (S23): its level meters redraw at 60 pictures a second, 95% of one core against 27% in software (`QSG_RENDER_LOOP=basic` 97%, `QSG_RHI_BACKEND=vulkan` doesn't start). Software GL draws the clips too, for 5 cores, hence software on Graphics "CPU". The old note is deleted once (`tawc-gpu` next to it); one that Audacity writes itself after a GPU failure stays. Existing installs get the wrapper from upkeep (below). Arch still ships Audacity 3 (wxWidgets), where all this does nothing. `installed` names the wrapper, so an Audacity installed by hand without it shows as not installed.
- LibreOffice (1.40.0; before it one "LibreOffice" app installed Writer, Calc, Impress and Draw): four apps, LibreOffice Writer, Calc, Impress and Draw, sharing `_libreoffice/parts.sh`. Debian installs `libreoffice-<part> libreoffice-gtk3`; Arch has only the one `libreoffice-fresh` package. Each records its part in `/etc/tawc/libreoffice/<part>` (the `installed` path, since on Arch every part's launcher comes with any of them) and hides the launchers of parts nobody picked with a copy of the package's `/usr/share/applications/libreoffice-<x>.desktop` in `/usr/local/share/applications` that adds `NoDisplay=true` and `X-TAWC-Hidden=true` (the mark that makes it TAWC's, so a copy the user made is never touched): the Start Center and Math, Base and Draw where they came along (Debian's Impress depends on Draw). TAWC's scan lets the first copy of an id win (notes/launcher.md). A suite the old app installed keeps its four launchers: the first run with no `/etc/tawc/libreoffice/` marks the parts whose launcher exists. `_libreoffice/cleanup.sh` forgets parts whose launcher was uninstalled and drops copies of launchers that are gone. The hidden copies are not refreshed on package upgrades (only their Name, Icon and Exec matter, for window icons). Uninstalling one part on Arch removes `libreoffice-fresh`, so every part (uninstall.sh lists it first). Checked with the harness (Debian and Arch, x86_64: Impress, then Draw, then uninstall) and on the tablet (1.40.0, Debian sid): Impress alone gave one "LibreOffice Impress" tile, no Draw or Start Center, and it started.
- Loupe: glycin sandboxes image loaders with bubblewrap. When bwrap fails with a namespace error or SIGSYS, glycin falls back to unsandboxed loaders by itself (`glycin-core/src/util.rs`, `RunEnvironment::HostBwrapSyscallsBlocked`). bwrap must stay installed: if it is missing glycin does not fall back and loading fails. `GLYCIN_DISABLE_SANDBOX=i-know-the-risks` forces the fallback.
- Android Debloater: `adb` only; the screen is TAWC's (notes/debloater.md). `cleanup.sh` drops the pairing key when adb is gone.
- Left out after a try (the user's call, 2027-01-02): **Signal**, which on a computer only works linked to a phone's Signal by QR code, and **Proton Mail**, whose desktop app wants a paid account. Both ran; Signal has its own apt repository for arm64 (`updates.signal.org/desktop/apt-arm64`) and is in Arch's `extra`. **Grayjay** (FUTO's video app): bad to use on a device, and its window is made for 900 points of width. It ran from Flathub's ARM build without Flatpak's sandbox, with .NET's address range limited (a 39-bit address space has no room for the default 256 GB).
- Syncthing: the package only. TAWC's Syncthing tile starts it, opens its page logged in and hides the package's two launchers (notes/syncthing.md); nothing is installed outside the package, so there is no `remove.sh` or `cleanup.sh`. Uninstalling the package keeps `/root/.local/state/syncthing` (keys, folders, database), like any app's settings.

## Android side

- **Entry points.** "+" on Apps and the distro's page (tawcroot installs whose `Distro.appFamily` is set: `debian` for Debian sid and Ubuntu, `arch` for Arch Linux ARM, Arch x86_64 and Manjaro; Void has none), and once after a new install: `Installer` adds the id to `Settings.appPickerPending`, and TAWC's home opens the page with Skip the next time it shows that distro. Imports don't. While something is installed, updated or removed there, that is shown instead (`Runs.running`).
- **Catalog.** `AppCatalog.load` reads `assets/apps/*/app.json` (ids starting with `_` and files are skipped) and sorts by category (browsers, office, media, internet, utilities, fonts), then name. An app is offered when it supports the family (a `<family>.sh` and an `installed` entry), the distro is not in its `skip`, and none of its `installed` paths exists in the rootfs, checked from Android with `NOFOLLOW_LINKS` so absolute guest symlinks count.
- **Picker.** `InstallAppsPage`: a search field, category headers, rows with icon, name, tag (Alpha, Proprietary), description and size, a checkbox; nothing ticked by default. `needs` (Extra fonts for the browsers and the LibreOffice apps) are ticked and locked with "Needed by ..." while something selected needs them (`AppCatalog.pulledIn`). The button shows the count and "up to" the summed sizes (shared libraries make the real total smaller).
- **Run.** Install copies the tree (without icons) to `<appData>/share/apps`, the guest's `/usr/share/tawc/apps` (`AppCatalog.syncGuestFiles`, which also drops files of apps a newer APK removed), and starts a run without a window ([terminal.md](terminal.md) "Runs"), whose page opens. The command (`AppCatalog.command`) is `bash /usr/share/tawc/apps/run.sh <family> <ids...>` in install order (needs first, `AppCatalog.installOrder`); its exit status is how the run ended.

- **Uninstall.** A tile's menu and its page offer Uninstall (user decisions 2026-12-12: any app a package owns or a catalog app made; the app plus dependencies nothing else needs; confirmed in the run's page). `TileActions` maps a scanned entry's desktop file to a guest path (`AppUninstall.guestPath`: the scan reports paths under the canonical rootfs, `/data/data/<pkg>/...`, while the app's rootfs path starts at `/data/user/0/<pkg>/...`, so both prefixes count; 1.7.0 checked only the latter and never showed the item on a phone); `AppUninstall.targetFor` picks the catalog app whose `desktop` lists it and has `remove.sh`, else the owning package from the rootfs's database (`var/lib/dpkg/info/*.list`; `var/lib/pacman/local/*/files` with `desc`'s `%NAME%`), read whole once and cached until `var/lib/dpkg/status` or `var/lib/pacman/local` changes; a file tawcroot turned into a hardlink (a host symlink to `tawcroot:link:<token>`) is read from `distros/<id>/tawcroot/link/<token>`. No item for built-ins, shortcuts, unowned files (`~/.local/share/applications`), base packages, or distros without `appFamily`. It syncs the scripts and starts a run of `bash /usr/share/tawc/apps/uninstall.sh <family> package <pkg> <base packages...>` or `... app <id>`; the tiles are read again when it ends.
- **uninstall.sh.** Waits for other package managers, then: Debian simulates `apt remove --autoremove`, prints the `Remv` list and asks y/N itself (apt asks only when it removes more than it was given), then runs it with `-y`; Arch runs `pacman -Rsc` (cascade, since plugin packages such as `vlc-plugin-*` depend on the app) with pacman's own question. Refused, nothing removed, when the planned removal holds a base package (`Distro.basePackages`, plus `base` on Arch). An app target asks y/N and sources `remove.sh`. Afterwards it drops `/etc/tawc/allow-root/*` records whose binary is gone and sources every `<id>/cleanup.sh` (Audacity's removes the `/usr/local/bin/audacity` wrapper once `/usr/bin/audacity` is gone; Firefox's removes the defaults file `prefs.sh` wrote, see notes/firefox.md). Packages a script installed explicitly next to the app (`qt6-wayland`, Zen's GTK libraries) stay, since nothing marks them as the app's.

- **Upkeep (1.47.0).** `apps/upkeep.sh <family>` gives apps installed by an older TAWC the packages their scripts add today; so far the browsers' codecs and, since 1.47.4, `libnotify` for their notifications (distros made before 2026-12-10 lack it). `AppUpkeep` decides with a few file checks after each GUI launch and runs it once per TAWC start, 20 s later, behind the running program (so the distro is unlocked and its ZeroTier networks are up), as a `GuestServices` helper with its own label in the session notification. A Files from before its thumbnail wrapper gets that too (`upkeep.sh <family> files`, without apt or network, when nothing else is missing). So does an Audacity with the software wrapper of 1.60.5 and older. It never runs twice for the same thing: `/etc/tawc/browser-codecs` and `/etc/tawc/browser-notifications` mark them done, so removing the package later is the user's choice. `/etc/tawc/upkeep-running` exists while packages change; if TAWC is closed meanwhile, the next run starts with `dpkg --configure -a`. Offline it fails and tries again at the next start. On Arch it never syncs the package lists (no partial upgrade). New needs of installed apps go here: extend `needed()` and the script together.

Unit tests: `AppUpkeepTest`, `AppCatalogTest` (parsing, ordering, needs, the command, the symlink-safe installed check), `AppUninstallTest` (dpkg and pacman database reading, target choice, cache invalidation, the command).

## Adding an app

1. Create `app/src/main/assets/apps/<id>/`; the id is lowercase with dashes.
2. Write `app.json` (one key per line, fields above) with `"size": {"debian": 0, "arch": 0}`.
3. Write `debian.sh` and/or `arch.sh`: a comment line saying what and why, then helper calls. They are sourced with `set -e`, so plain commands are enough. Use `$(tawc_arch)` for architecture-specific URLs; both aarch64 (phones) and x86_64 (emulator) must work. Install what the script itself needs (`tawc_need curl` on Debian).
4. Add `icon.png`: the official icon, 256x256 with a transparent background (render SVGs with `rsvg-convert -w 256 -h 256 -a -b none`, pad with ImageMagick `-background none -gravity center -extent 256x256`). Add a row to "Icon sources".
5. Measure: `scripts/test-app-scripts.sh size --write <id>` fills `size` (and checks `installed`); then `scripts/test-app-scripts.sh functional <id>` on arm64.

Not offered:

- Ladybird (removed in 1.6.3): its garbage collector reserves 4 TiB + 32 GiB of address space per tab process (`Libraries/LibGC/PrimitiveStorage.h`, `default_cage_size`), more than Android kernels' 39-bit (512 GiB) user address space, so every tab dies with `mmap: Cannot allocate memory` at `LibGC/CAPI.cpp` and restarts in a loop. No TAWC-side fix; it works only on 48-bit kernels.

## Icon sources

| App | Source | License |
|-----|--------|---------|
| firefox | https://raw.githubusercontent.com/mozilla-firefox/firefox/main/browser/branding/official/default256.png | Firefox logo, Mozilla trademark (source tree MPL-2.0) |
| chromium | https://raw.githubusercontent.com/chromium/chromium/main/chrome/app/theme/chromium/product_logo_256.png | BSD-3-Clause |
| zen | https://raw.githubusercontent.com/zen-browser/desktop/dev/configs/branding/release/logo256.png | MPL-2.0 |
| libreoffice-writer, -calc, -impress, -draw | https://raw.githubusercontent.com/LibreOffice/core/master/sysui/desktop/icons/hicolor/scalable/apps/{writer,calc,impress,draw}.svg | MPL-2.0; LibreOffice is a trademark of The Document Foundation |
| sublime-text | `/opt/sublime_text/Icon/256x256/sublime-text.png` from https://download.sublimetext.com/files/sublime-text_build-4215_amd64.deb | Proprietary, Sublime HQ |
| papers | https://gitlab.gnome.org/GNOME/papers/-/raw/main/data/icons/scalable/apps/org.gnome.Papers.svg | GPL-2.0-or-later |
| gnome-text-editor | https://gitlab.gnome.org/GNOME/gnome-text-editor/-/raw/main/data/icons/org.gnome.TextEditor.svg | GPL-3.0-or-later |
| vlc | https://raw.githubusercontent.com/videolan/vlc/master/share/icons/256x256/vlc.png (mirror of code.videolan.org) | GPL-2.0-or-later; the cone is a VideoLAN trademark |
| audacity | https://raw.githubusercontent.com/audacity/audacity/master/share/icons/AppIcon/AU4_AppIcon_256x256.png | GPL-3.0; Audacity is a trademark of Muse Group |
| easyeffects | https://raw.githubusercontent.com/wwmm/easyeffects/v8.3.3/src/contents/icons/com.github.wwmm.easyeffects.svg | GPL-3.0-or-later |
| loupe | https://gitlab.gnome.org/GNOME/loupe/-/raw/main/data/icons/hicolor/scalable/apps/org.gnome.Loupe.svg | GPL-3.0-or-later |
| remmina | https://gitlab.com/Remmina/Remmina/-/raw/master/data/desktop/scalable/apps/org.remmina.Remmina.svg | GPL-2.0-or-later |
| nautilus | https://gitlab.gnome.org/GNOME/nautilus/-/raw/main/data/icons/hicolor/scalable/apps/org.gnome.Nautilus.svg | GPL-3.0-or-later |
| gnome-calculator | https://gitlab.gnome.org/GNOME/gnome-calculator/-/raw/main/data/icons/hicolor/scalable/apps/org.gnome.Calculator.svg | GPL-3.0-or-later |
| file-roller | https://gitlab.gnome.org/GNOME/file-roller/-/raw/master/data/icons/hicolor/scalable/apps/org.gnome.FileRoller.svg | GPL-2.0-or-later |
| baobab | https://gitlab.gnome.org/GNOME/baobab/-/raw/main/data/icons/hicolor/scalable/apps/org.gnome.baobab.svg | GPL-2.0-or-later |
| gnome-system-monitor | https://gitlab.gnome.org/GNOME/gnome-system-monitor/-/raw/main/data/icons/public/hicolor/scalable/apps/org.gnome.SystemMonitor.svg | GPL-2.0-or-later |
| keepassxc | https://raw.githubusercontent.com/keepassxreboot/keepassxc/develop/share/icons/application/scalable/apps/keepassxc.svg | LGPL-2 (Lorenzo Stella, per KeePassXC's COPYING) |
| syncthing | https://raw.githubusercontent.com/syncthing/syncthing/main/assets/logo-only.svg (also the tile's `ic_syncthing.png`; the notification icon is its white parts) | MPL-2.0 (syncthing/syncthing) |
| extra-fonts | Made for TAWC, SVG below | Same as TAWC |
| world-fonts | Made for TAWC, SVG below | Same as TAWC |

The two font icons, rendered with DejaVu Serif Bold and Noto Sans CJK SC Bold installed (`fonts-dejavu-core fonts-noto-cjk`):

```svg
<!-- extra-fonts -->
<svg xmlns="http://www.w3.org/2000/svg" width="256" height="256" viewBox="0 0 256 256">
  <defs><linearGradient id="bg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#62a0ea"/><stop offset="1" stop-color="#1c71d8"/></linearGradient></defs>
  <rect x="16" y="24" width="224" height="216" rx="40" fill="#1a5fb4"/>
  <rect x="16" y="16" width="224" height="216" rx="40" fill="url(#bg)"/>
  <text x="128" y="172" text-anchor="middle" font-family="DejaVu Serif" font-weight="bold" font-size="136" fill="#ffffff">Aa</text>
</svg>
<!-- world-fonts -->
<svg xmlns="http://www.w3.org/2000/svg" width="256" height="256" viewBox="0 0 256 256">
  <defs><linearGradient id="bg" x1="0" y1="0" x2="0" y2="1"><stop offset="0" stop-color="#ffa348"/><stop offset="1" stop-color="#e66100"/></linearGradient></defs>
  <rect x="16" y="24" width="224" height="216" rx="40" fill="#c64600"/>
  <rect x="16" y="16" width="224" height="216" rx="40" fill="url(#bg)"/>
  <text x="128" y="180" text-anchor="middle" font-family="Noto Sans CJK SC" font-weight="bold" font-size="150" fill="#ffffff">文</text>
</svg>
```

## Testing

`scripts/test-app-scripts.sh` runs run.sh in throwaway copies of rootfs dirs built like a fresh TAWC install. Each run is a privileged Docker container (image `tawc-appscripts-helper:1`, built on first use) that chroots into a copy under `tmp/app-scripts/runs/`; arm64 runs go through the host's qemu-user binfmt. Rootfs dirs live in the work dir rather than Docker's image store, which keeps gigabytes off the root filesystem.

```bash
scripts/test-app-scripts.sh base [--rebuild] [--refresh] [FLAVOR...]   # build base rootfs dirs
scripts/test-app-scripts.sh size [--write] [-j N] [--family F] [ID...] # x86_64: one fresh copy per app
scripts/test-app-scripts.sh functional [--keep] [--family F] [ID...]   # arm64: all ids in one copy per family
scripts/test-app-scripts.sh run [--keep] FLAVOR ID...                  # one run.sh, output on the terminal
scripts/test-app-scripts.sh shell FLAVOR                               # bash in a fresh copy
scripts/test-app-scripts.sh clean [--all]                              # delete runs (and bases and caches)
```

- Flavors: `debian-amd64`, `debian-arm64`, `arch-x86_64`, `arch-aarch64`. Bases come from the same sources and checks as the app: the debuerreotype sid rootfs verified against its OCI manifest digest, the Arch x86_64 bootstrap and the ALARM tarball verified with the keys in `app/src/main/res/raw/`. The harness reads base package lists, dpkg path-excludes and pacman NoExtract, purge and cruft lists from `AptCommon.kt` and `ArchPacmanCommon.kt`, and replays the configure, init and base-package steps. `base --rebuild` before a size sweep keeps `pacman -Syu` and apt upgrades out of the deltas.
- Test-only differences: downloaded packages are kept (`zz-tawc-test-keep-debs` apt config, no `tawc-clear-cache.hook`) and hardlinked to and from `tmp/app-scripts/cache/<flavor>/`, so reruns do not download again and parallel runs share no apt lock; `DEBIAN_FRONTEND=noninteractive` (override with `TEST_ENV`); stdin is `/dev/null`, so an unexpected prompt fails the app instead of hanging.
- `size` installs each app (plus needs) into its own fresh copy, checks every `installed` path, and prints a table of the added MB rounded up to the next 10; `--write` stores them in app.json. Disk use is counted as a 4 KiB-block filesystem would (each file rounded up to 4 KiB, directories 4 KiB, hardlinks once), independent of the host filesystem, after the package cache is moved out.
- `functional` proves the arm64 repos and downloads: debian-arm64 and arch-aarch64 run every supported id in one run.sh call. Allow an hour or more under emulation.
- `POST_CMD` (a shell snippet) runs in the chroot after run.sh, for ad hoc checks such as `ldd`, and for uninstall tests: pipe `yes` or `echo n` into `bash /usr/share/tawc/apps/uninstall.sh ...` (the chroot can't see `/w`, so put the snippet itself in `POST_CMD`).
- Logs: `tmp/app-scripts/logs/`; results: `tmp/app-scripts/results/`. Override the work dir with `TAWC_APPSCRIPTS_WORK`, the per-run timeout with `TAWC_APPSCRIPTS_TIMEOUT` (default 4h). Run and base dirs are root-owned; remove them with `clean`.
- Not covered: tawcroot itself (fake root, Android kernel, no user namespaces), GPU and Wayland, so apps are installed but not started. Docker's kernel allows namespaces, so bwrap works there unlike on a phone.
- Needs Docker with `--privileged`, and for arm64 the qemu-aarch64 binfmt handler (`docker run --privileged --rm tonistiigi/binfmt:qemu-v10.2.3 --install arm64`; gone after a host reboot).
