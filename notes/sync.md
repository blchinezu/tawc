# Sync between devices

Keeps a distro's websites, tiles, apps, packages, repositories, ZeroTier networks and battery settings the same on every device, also changes and removals. Off by default, per distro (Settings, the distro's card, "Sync"). Code: `app/src/main/java/me/phie/tawc/sync/`.

TAWC only reads and writes a folder. Something else carries it between devices, usually Syncthing in a distro; TAWC never starts that and never polls. It looks when a file in the folder or in the distro changes (`FileObserver`), when one of its screens comes up, when a network appears while something waits, and when a program ends while something waits for that. With sync off everywhere nothing of this runs.

## Folder

`<picked folder>/<share>/<device>.json` and `<share>/icons/<hash>.png`.

- The picked folder is a path as a distro's programs see it (`GuestFolder`), so it can be in a bind. A bind that is read-only can't be picked; for others the picker says that Android apps can read and change it. Any distro of the device may hold it, and one folder usually serves all.
- The share is the distro's name unless changed. Same share means the same content, also for two distros of one device.
- One file per device, written only by that device, with every item as it knows it. So Syncthing never has two versions to choose from. Readers merge the files item by item. `.sync-conflict` copies are read like any other file; a device deletes only those of its own file.
- Files are written under names Syncthing ignores (`.syncthing.*.tmp`) and renamed. Icons go first. An icon nobody names goes after 30 days.
- `format` 1. A file with a higher one is left alone and the user is told to update. Item kinds a TAWC doesn't know are kept and passed on, so are packages of another kind of distro.

## Items

`SyncItem(time, by, data)`; without data it is deleted. The newer version wins, by time and then by device. A change is stamped later than the version it replaces, so a slow clock still gets through.

| Key | Content |
| --- | --- |
| `tile:<id>` | a website or tile of the user's own |
| `change:<entry id>` | what the user changed about another tile |
| `zerotier` | all networks linked to the distro, in one |
| `settings` | the distro's own battery choices and blur in recent apps, in one (`SettingsSync`) |
| `app:<catalog id>` | an app of Install apps, for every family |
| `package:<distro key>:<name>` | a package the user installed |
| `repo:<distro key>:<name>` | a repository with its keys |

An icon picked from a theme goes by name, so it shows where that distro has it; pictures (a website's own, loaded ones) go as files. `exec` of a website is only a fallback: the browser is chosen at each start.

Of the tiles TAWC brings itself only the hiding is synced, but all of Syncthing's settings (since 1.70.0). A tile's battery choices and blur are part of it. A website follows its browser's and those the distro's, so with all three synced it is treated the same everywhere. The settings item came after the others (1.69.6): a distro without a trace of it puts both sides together, as in a first sync. The battery page loads again when sync changed something (`SyncEngine.changes`), as a pick saves all its choices.

What stays on the device: scaling, resolution, refresh rate, pins on Android's home screen (a pinned tile's picture follows), logins, the ZeroTier identity and what is connected.

## State

`<distros>/<id>/sync/` has `config.json` and `state.json` (`SyncState`): the items as last known and, per item, the version dealt with and a hash of what is here (`Applied`). That tells a change made here from one that came from elsewhere. It is next to the rootfs, so exports leave it out (an imported distro starts with sync off) and deleting the distro takes it.

`SyncPass` is one look and has no Android in it; `SyncPassTest` runs whole devices in temporary folders. `state.next.json` announces a write of the launcher store: cut off in between, a tile from elsewhere would otherwise look like one made or deleted here.

Nothing is ever removed because something is missing:

- The first sync with a folder or share, and the first after turning sync on again, puts both sides together. It shows what comes and goes and asks once.
- A missing folder pauses sync with a notification; it is never made anew. An empty one is filled again.
- A lost `entries.json` is filled from the state. An unreadable network list is left out.
- Deleting a distro says nothing to the others.

## Apps and packages

`Inventory` compares three things: the package database (installed and asked for, not a dependency), the package manager's log, and the catalog's `installed` paths.

- A package counts as the user's when the log shows them installing it. TAWC's own commands are told apart by `DPkg::Lock::Timeout=600` (apt) or `--needed --noconfirm` with only words of the install scripts (pacman); base installs by at least three base packages.
- An uninstall counts only when a removal command took it (`apt remove`, `pacman -R`, TAWC's Uninstall) or `/var/log/tawc-apps.log` names the app. What an upgrade dropped is only marked as not here, and isn't put back until there is a newer version.
- The log is read on from where it was left. A replaced log says nothing about removals.
- Repositories: TAWC's own, the ones the install scripts add, `file:` ones and any with a login stay out. pacman's keys go along; which ones and in what order doesn't count as a difference, or two devices would correct each other for ever.

`SyncInstalls` does the rest, in the background and one distro at a time: removals, then repositories, then installs. A run is an operation (`sync:<id>`), so it has a progress notification with the log and Cancel. The scripts are those of Install apps without anyone to answer: [app-installer.md](app-installer.md), "Unattended runs".

What an install waits for, in this order: the user's answer (when set to ask, or after Cancel), the distro being unlocked, changed networks, a network at all, the distro's ZeroTier network, consent for mobile data. Uninstalls wait until nothing of the app runs, which the files its programs have mapped tell (a command line only says `xterm`). After Exit nothing starts until the distro is opened again.

- Mobile data asks with the size unless "Install over mobile data" is on. Roaming always asks. The phone moving to such a network during a download ends the download; packages being put in place are always finished.
- Something that would remove other packages the user wanted isn't done: `takes` (uninstall) and `removes` (install) become a question.
- Questions come up on the distro's home, elsewhere as a notification. "Later" holds for four hours and for that distro only; the sync screen shows them all along.
- Failed: again at the next opening, three times in all. Losing the network isn't a failure.

## ZeroTier

The networks linked to a distro are one item, so replacing one happens in one step and the distro is never open in between (`ZtSync.plan`, `ZeroTier.applySynced`). It waits until nothing runs in any distro the change touches, and installs wait for it. Not looked at while the ZeroTier screen is open: what is there may be half set.

- A network gone elsewhere is removed here unless another distro uses it; then it is only unlinked.
- `ZtNetwork.waiting`: came from elsewhere and hasn't let this device in yet. The start gate doesn't wait for such a network, unless it routes everything. Once its controller refuses the device, TAWC shows the node ID to allow in ZeroTier Central. The node runs for 30 s after such a network came and when the distro is opened, to see whether it was allowed.
- A change that ends "Route all traffic" is applied without a question; a notification says so.
- Installs never connect a network by themselves. For a distro that routes everything through one, its home asks: connect, or install without. Without means tawcroot's `-d` for the installer's processes only: they follow `netpolicy-direct` (what the distro would have without networks of its own), everything else in the distro keeps `netpolicy`. The same goes for a network that is off for the Wi-Fi, and for normal networks that aren't connected.

## Not tested on a device

The `settings` item (1.69.6, unit tests only), roaming (mobile data was tested with a Wi-Fi marked as metered; changing that mark by adb ends wireless debugging), the notice with the node ID (needs a network that refuses the device), and an Arch distro. The scripts are tested for both families in throwaway systems, everything else in `SyncPassTest` and with two Debian distros on one tablet.
