# Sync between devices

Keeps a distro's websites, tiles, apps, packages, repositories, ZeroTier networks, battery settings and the lock password the same on every device, also changes and removals. Off by default, per distro (its page, "Sync with other devices"). Code: `app/src/main/java/me/phie/tawc/sync/`.

TAWC only reads and writes a folder. Something else carries it between devices, usually Syncthing in a distro; TAWC never starts that and never polls. It looks when a file in the folder or in the distro changes (`FileObserver`), when one of its screens comes up, when a network appears while something waits, and when a program ends while something waits for that. With sync off everywhere nothing of this runs.

## Folder

`<picked folder>/<share>/<device>.tawc` and `<share>/icons/<name>.tawc`, all encrypted (below).

- The picked folder is a path as a distro's programs see it (`GuestFolder`), so it can be in a bind. A bind that is read-only can't be picked; for others the picker says that Android apps can delete or damage what is there. Any distro of the device may hold it, and one folder usually serves all.
- The share is the distro's name unless changed. Same share means the same content, also for two distros of one device.
- One file per device, written only by that device, with every item as it knows it. So Syncthing never has two versions to choose from. Readers merge the files item by item. `.sync-conflict` copies are read like any other file; a device deletes only those of its own file.
- Files are written under names Syncthing ignores (`.syncthing.*.tmp`) and renamed. Icons go first. An icon nobody names goes after 30 days.
- A file of a higher format (the byte in its header, or `format` in the JSON inside) is left alone and the user is told to update. Item kinds a TAWC doesn't know are kept and passed on, so are packages of another kind of distro.

## Encryption

Since 1.75.0 nothing in the folder is readable or believed without the passphrase, which the user types once per device (`ShareBox`, pure; `ShareBoxTest`, `SyncPassTest`). There is no way back to plain files.

- **The passphrase** is one for all distros of the device, at least 8 characters, kept encrypted by Android's keystore in `files/sync-passphrase` (`Passphrase.Store`). Turning sync on asks for it first. Without one sync is paused (`Paused.NO_PASSPHRASE`): a notification, a question on the distro's home once per start of TAWC, and a button on the sync screen. Nothing is read or written meanwhile.
- **A file** is a header in plain (`TAWCSYNC`, format 2, rounds, salt, a check of the key) and AES-256-GCM. The key comes from PBKDF2-HMAC-SHA256 with 600,000 rounds. The header, the share's name and the device's are additional data, so a file only opens as what it is: not for another device, not in another share. A conflict copy opens as its device's.
- **Icons** have a key of their own. Their names are an HMAC of the content's hash, as the hash itself would tell which icon it is, and their IV comes from the content, so all devices write the same bytes.
- **The salt** of a device's first file is made up there (`Passphrase.salt`). Of several in a share everybody writes with the first in order, so devices that began separately end up with one.
- **What doesn't open** is left out and takes nothing away. A header whose check doesn't fit means another passphrase, which the sync screen says ("Encryption"); anything else is a damaged or foreign file.
- **A new passphrase** (`Passphrase.fit`, `replaces`): when other devices have a different one the user chooses between trying again and making this the new one. Then this device writes everything anew, and the others ask for it. What changed on either side meanwhile is merged afterwards.
- **Plain files of before 1.75** (`<device>.json`, `icons/<hash>.png`) are never taken anything from. A device deletes its own and the others' once it knows all that is in them (`SyncFolder.dropPlain`); one with something newer waits for its device. `state.json` stays, so the update isn't a first sync.
- **Still visible** to whoever has the folder: the names of the shares (the distros' names unless changed), the device ids, sizes and times. Old plain files can live on where the carrier keeps versions (Syncthing's `.stversions`).

## Items

`SyncItem(time, by, data)`; without data it is deleted. The newer version wins, by time and then by device. A change is stamped later than the version it replaces, so a slow clock still gets through.

| Key | Content |
| --- | --- |
| `tile:<id>` | a website or tile of the user's own |
| `change:<entry id>` | what the user changed about another tile |
| `group:<id>` | the name of a group of Apps; of an automatic one only once it was renamed |
| `groups` | the order of the groups, in one |
| `zerotier` | all networks linked to the distro, in one |
| `lock` | the lock password, as a slow hash ([distro-lock.md](distro-lock.md)) |
| `passwords:<id>` | the saved passwords of the SSH connection `tile:<id>`, encrypted once more |
| `folder:<id>` | a remote folder ([remote-folders.md](remote-folders.md)): the key of its tile, both places, its two choices. Applied once nothing of the distro runs |
| `passphrase` | what the passphrase for those can be checked with |
| `settings` | the distro's own battery choices, blur in recent apps and fullscreen with keyboard and mouse, in one (`SettingsSync`) |
| `app:<catalog id>` | an app of the catalog, for every family |
| `package:<distro key>:<name>` | a package the user installed |
| `repo:<distro key>:<name>` | a repository with its keys |

An icon picked from a theme goes by name, so it shows where that distro has it; pictures (a website's own, loaded ones) go as files. `exec` of a website is only a fallback: the browser is chosen at each start.

Of the tiles TAWC brings itself only the hiding and the group are synced, but all of Syncthing's settings (since 1.70.0) and the Terminal's (since 1.74.0). A tile's battery choices, blur, fullscreen with keyboard and mouse and lock are part of it, as is everything else in its form (`TileSyncTest.everySettingOfATileIsSyncedButWhatFitsOneScreen` fails for a new field that isn't). A synced change of the pointer emulation or keyboard button reaches open windows too. A website follows its browser's and those the distro's, so with all three synced it is treated the same everywhere. The settings item came after the others (1.69.6): a distro without a trace of it puts both sides together, as in a first sync. The battery page loads again when sync changed something (`SyncEngine.changes`), as a pick saves all its choices.

What stays on the device: scaling, resolution, text size, refresh rate, everything app-wide but the lock password (also the pointer emulation of tiles without a choice), the distro's own lock, ando, binds and mirror, the default browser, SSH keys, what programs were allowed (shortcuts, typing, location), the passwords of KeePassXC's databases ([keepassxc.md](keepassxc.md)), pins on Android's home screen (a pinned tile's picture follows), logins, the ZeroTier identity and what is connected.

## Groups

The groups of Apps ([home.md](home.md) "Groups"), since 2.3.0 (`GroupSync`, pure, `GroupSyncTest`). What is in a group is a field of the tiles; the names and the order have items of their own, so a group added on one device and another one moved on the other are both kept. A device nobody arranged anything on says nothing about the order.

- **The same name on two devices** is one group: when they join, the local one takes the id of the other; made later on both apart, the one with the lower id stays. The tiles of the other are moved in the same look (`LauncherEntries.regrouped`), which the next one sends as changes of those tiles.
- **A group the order doesn't have yet** comes first, on every device alike, and isn't sent as another order.
- **Older versions** keep and pass on both items and the field, and show their three groups as before.

## Passwords

The passwords of SSH connections ([terminal.md](terminal.md) "SSH connections"), since 1.74.0. They are encrypted with the passphrase once more inside the file, so that `state.json` on the device doesn't have them in plain (`PasswordSync`, pure; `SyncPassTest`).

- **Encryption:** as for the files, with the item's key as additional data, so one tile's box doesn't open as another's. The `passphrase` item has the salt, the rounds and a check text; the first device with a password makes it, and a new passphrase replaces it.
- **Encrypted with another passphrase,** they are passed on and wait; the tiles sync all the same.
- **What changed here** shows in an HMAC of the passwords with a key made up on the device (`Passphrase.own`), so `state.json` says nothing about them and a new passphrase isn't a change of every password.
- Passwords this device can't read any more (a keystore that lost its key) are taken from the folder again and never count as deleted. Those of a deleted tile are deleted with it.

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

`SyncInstalls` does the rest, in the background and one distro at a time: removals, then repositories, then installs. A run is an operation (`sync:<id>`), so it has a progress notification with the log and Cancel. The scripts are those of the catalog without anyone to answer: [app-installer.md](app-installer.md), "Unattended runs".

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

The `settings` item (1.69.6, unit tests only), SSH connections and their passwords (1.74.0, unit tests only), the encryption, the update from plain files and the lock password (1.75.0, unit tests only), roaming (mobile data was tested with a Wi-Fi marked as metered; changing that mark by adb ends wireless debugging), the notice with the node ID (needs a network that refuses the device), and an Arch distro. The scripts are tested for both families in throwaway systems, everything else in `SyncPassTest` and with two Debian distros on one tablet.
