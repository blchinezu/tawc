# Disk Usage Analyzer: count the Android binds

Status: on hold (2026-12-22), nothing implemented. The user scans with "Scan Folder..." and "Recursively analyze mount points" instead, which works and is fast enough. Checked against Baobab 50.0 (Debian sid 50.0-2, Arch 50.0-1).

## Why the binds are missing

Baobab's "Home Folder" and "Computer" entries always scan with `EXCLUDE_MOUNTS`: a folder whose device number (`st_dev`) differs from the scan's starting folder is dropped without a trace (`baobab-scanner.vala`, `add_directory`). The rootfs lies on Android's `/data`; shared storage is a separate FUSE filesystem, so every bind of it has another device number. No preference changes this. Listing the binds in the mount table wouldn't fix the two entries; by GLib's rules it would only add separate ones for binds under `~`, in Files' sidebar too.

Not yet confirmed on a device: `stat -c '%d %n' ~ ~/Downloads /home/android` should print a different number for the binds.

## What was tried (container, the real Debian package, `strace` on folder opens)

| Scan | Binds | Other |
|---|---|---|
| Home or `/`, default | skipped | |
| Home, `--all-file-systems` | included | |
| `/`, `--all-file-systems` | included, but `Download` opened twice (`/root/Downloads` and `/home/android/Download`) | walks `/proc`, `/sys`, `/android` |
| Home or `/`, with the probe library | included, each folder once | `/proc`, `/sys`, `/android` still skipped |

The probe is `tmp/baobab/probe/shim.c`, throwaway code. Not measured: scan time on a phone, the window itself.

## Plan

1. **Measure first** on the tablet: the device numbers, and the time for `baobab -a ~` and a scan of shared storage (FUSE plus tawcroot, a stat per file). If it is very slow, look at that before the rest.
2. **`libtawc-baobab.so`** (new `baobab/`, built like `vkredirect/`: libc only, `LD_PRELOAD`). It wraps the public GLib calls Baobab makes and changes only the device number Baobab sees:
   - A storage bind and everything on its device report the rootfs's number, so they are scanned.
   - A bind whose host folder lies inside another bind that the same scan reaches is skipped, so nothing counts twice. "Computer" counts `Download` under `/home/android`; "Home Folder" counts it under `~/Downloads`. Decided by path (`g_file_get_child`), not by which is met first as in the probe.
   - Never included: `/android` (a bind of the Android root), `/proc`, `/sys`, `/dev`, Android's system partitions.
   - It clears `LD_PRELOAD` once loaded, so programs started from Baobab don't get it. If a later Baobab stops using these calls, the result is today's behaviour.
3. **Delivery**: from `prepareSpawn`, next to `UserDirs.apply`, state-based: when `/usr/bin/baobab` exists, write `/etc/tawc/binds` (guest and host path of each storage bind), `/usr/local/bin/baobab` and a D-Bus service copy marked as TAWC's (as for Files); remove them when Baobab is gone. Existing installs get it on the next start, so no migration and no reinstall.
4. **Tests**: unit tests for the file writing and the nested-bind rule; the container check above as a script (both scans, each bind once, `/proc` untouched); on the tablet: Home, Computer, a single bind, a bind added and removed, start from the tile and from Files, moving a file on a bind to the trash.
5. **Docs**: `notes/external-binds.md`, `notes/app-installer.md`, `notes/building.md`; then delete this plan.

## Rejected

- **The same device number for every program** (in tawcroot): file copy, move, sync and trash tools use it to tell files and filesystems apart, so it risks data loss.
- **A wrapper that only adds `--all-file-systems`**: opens straight into one scan and leaves the two entries as they are; on `/` it double counts and walks `/proc`.
- **Excluding folders with Baobab's own setting**: it also blocks scanning them on purpose, and marks the parent folders with an error.
- **A patched Baobab**: a package of our own to rebuild for every release.

## Limits that stay

Android hides other apps' private data and `Android/data` and `Android/obb` from TAWC, so the total stays below the one in Android's Settings.
