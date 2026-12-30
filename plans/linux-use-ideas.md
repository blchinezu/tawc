# Ideas: more uses for TAWC

**Status: ideas only, written down 2026-12-24. None is confirmed; don't start any without the user's go.**

The user already replaced Android's browser and Syncthing with Linux versions and wants to use the Linux system where possible. The packages named are in Debian sid for arm64 (checked 2026-12-24), except Obsidian. Nothing here was tested in TAWC except what is already in Install apps.

## First candidates

- **Backups:** `restic` (or `vorta`, a GUI for Borg) for photos, documents and the Linux home, encrypted and with history, to a PC over ZeroTier or to a cloud through `rclone`. Syncthing is no backup: deletions sync too. Other Android apps' private data is out of reach. Open: where the backups go.
- **Script tiles on the home screen** (`+`, Add entry, Add to home screen): back up now; download the video whose link was copied (`yt-dlp`, `wl-clipboard`); make a scanned PDF searchable (`ocrmypdf`); remove location data from photos (`exiftool`); shrink a video (`ffmpeg`). To check: `wl-paste` only works from the focused terminal tab ([clipboard.md](../notes/clipboard.md)), so whether it can read right as the tile opens.
- **The S23 as a PC:** DeX with a monitor, keyboard and mouse; Zen, LibreOffice, Files, Sublime Text, and Remmina for the real PC. TAWC works in DeX since 1.61.0 ([multi-activity.md](../notes/multi-activity.md), "More than one display").

## Replacing Android apps

- **PDF and handwriting:** Xournal++ with the S Pen, `pdfarranger` for pages. No pen pressure until `zwp_tablet_v2` is done ([input.md](../notes/input.md)).
- **Passwords:** KeePassXC (in Install apps) with its database in Syncthing, opened with the fingerprint, and its Auto-Type in the windows of its distro ([keepassxc.md](../notes/keepassxc.md)). No autofill in Android apps.
- **Email:** Thunderbird. New mail alerts need "normal" in the background and no closing ([battery.md](../notes/battery.md)), which costs battery.
- **Photos:** digiKam, darktable; better suited to the tablet.
- **Notes:** Obsidian's arm64 AppImage, unpacked, since AppImages normally need FUSE.

## Only with Linux

- **The phone managing itself:** `adb` to the same phone through Wireless debugging: remove preinstalled apps, read logs, change hidden settings. Every program in the distro gets that access too, so turn it off afterwards.
- **Small servers on 127.0.0.1:** Radicale (calendar, contacts), Kiwix (offline Wikipedia), `llama.cpp` (offline AI). All Android apps share that address, so they need a password. They don't start at boot, and Exit stops them.
- **Offline transcription:** `whisper.cpp`.

## Better left on Android

Banking, calls, SMS, camera, navigation, chat apps that must always notify, and video streaming (no hardware decoding, [video.md](../notes/video.md)).

## Possible TAWC work

- Add the programs that prove useful to Install apps.
- Ready-made script tiles.
- Start chosen servers from a tile with their own notification, as [Syncthing](../notes/syncthing.md) does.
