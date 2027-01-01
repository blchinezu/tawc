# Remote folders

Folders of other machines, over SSH, as if they were the distro's own. Set up per distro ("Remote folders" on its page, tawcroot installs only), listed as disks in the sidebar of Files. Code: `folders/` in the app, `tawcroot/src/remote.c`, `compositor/src/folders_jni.rs`. Since 2.2.1.

## What the user sees

- A folder is an SSH tile, a folder on its machine, a place in the distro, "Always mount at start" (off) and "Read-only" (off): `RemoteFolder`, stored in `<distros>/<id>/folders.json` (`FolderStore`), shown by name everywhere. It has no login of its own: both ways, the entry machine and the passwords are the tile's, and a changed tile counts from the next mount (only direct or VPN is looked at again with each connection). The tile's "Then run" isn't used. Deleting a tile names the folders that use it; they stay and need another one. Without its tile a folder can't be mounted and nothing is asked for it.
- Mounted by a tap in Files or on the page, after the fingerprint or the lock password (`FolderAsk.unlock`). "Always mount at start": with the first program or terminal of the distro (`FolderGate`), one question for all of them, none if the distro or the tile was unlocked just before (`DistroLock.answered`). Opening or unlocking a distro mounts nothing. The program doesn't wait for the machine, only what goes into the folder does.
- Ejected from the sidebar, the page, by Exit or "Close" (`Folders.close`, after the programs ended) and when nothing of the distro ran for a minute. Eject uploads what is left, then deletes the local copies. With a file open for writing, or a large one open at all, it refuses, as for a disk; a small one that a program only reads stays readable for it. For 0.7 s after it the folder itself "doesn't exist" and its inode was moved: that is what makes a file manager that shows it go elsewhere instead of showing an empty folder (`FolderTree.moveAway`).
- Exit waits while uploads go on, up to 20 s without progress and 60 s in all. What is left stays in the private folder and goes up with the next mount. If the tile's machine or the folder's path is another one by then, a question names both places; without a yes the folder isn't mounted and the files stay. A folder removed from the settings with such files: they are put at its place in the distro.
- Without a network it tries less and less often, up to once a minute; at once when the network changes or a program wants something.
- A dropped connection or another network connects again by itself, without a question, and with the tile's other way if that fits now. Programs wait 20 s, then get an error.
- Android asks for nothing: no permission, no mount.

## How it works

Android lets no app mount anything or open `/dev/fuse` (SELinux `neverallow`), so sshfs and gvfs' own folder can't work. A remote folder is a tawcroot bind ([tawcroot/path-translation.md](tawcroot/path-translation.md)) whose source is a folder of copies in TAWC's private data: `<distros>/<id>/tawc-remote/<folder>/tree`. The kernel answers nearly every call from there, and tawcroot asks the app before a path in it is used.

**tawcroot** knows such a bind by `/tawc-remote/` in its source. It asks over the abstract SEQPACKET socket `\0tawc-remote-<uid>`: one request (40 bytes and three paths), one answer (result, an fd if there is one, up to 4096 bytes). Nobody listening means `ENOTCONN`: the bind is there before mounting and after ejecting, and is never an empty folder. The wait is a handoff as for other blocking calls, then the whole call runs again and finds its answer, which holds for up to 3 s. Paths elsewhere cost nothing extra (3 us with and without a remote folder). `/proc/self/mountinfo` shows the type `fuse.sshfs`, by which GLib takes it for a network folder: no thumbnails, no search in subfolders unless set, "delete" instead of the trash.

**The app** (`FolderServer`, `FolderTree`):

- Listing: the remote folder is listed and becomes empty files of the right size, date and mode. Up to 20 s old it is used while a new one is fetched, and also as it is when a program reads many files in a row, but never for writing. A program that goes through folder after folder (the third in a row) gets the next ones listed ahead, up to 256 below where it is and 64 beside that. Folders that a program watches are listed again every few seconds while TAWC is in front.
- A listed file whose contents aren't here is *hollow*: it has the nanoseconds 246813579 as its last access (`FolderDisk.HOLLOW_NS`, `TAWC_REMOTE_HOLLOW_NS`; blocks on disk say nothing, f2fs keeps small files in the inode). tawcroot looks at it after every open and asks again if the contents went away since the answer, at most three times, then `EIO`. A hollow file is never uploaded. So zeros can't be taken for contents on either side.
- Reading: up to 1 MB a file is fetched whole into the same inode (a swapped file makes `tar` and `cp` complain), small neighbours ahead of time. Larger ones are `StorageManager.openProxyFileDescriptor` with read-ahead over a second connection, so only what is read is transferred. A file opened for changing is always fetched whole.
- tawcroot covers what such descriptors lack: locks (always succeed), opening again through `/proc/self/fd`, `fstat`, `readlink`. Read-only maps work.
- Writing: in the copy, uploaded 0.4 s after the last close, under another name first and then renamed. Never while a program has the file open for writing or was just told that it may open it (`isInUse`): half a change must not get there. Before the first write the other machine is asked whether the file may be written, so that no program hears "saved" of what can never get there; without a connection that waits, while one that is already open goes on. A program that wants the file while it is being uploaded stops a large upload (`Yield`), at most five times in a row. Programs that write a temporary file and rename it cost one upload. `fsync` is about the copy only and doesn't wait for the upload: that would make every small file of git a round trip.
- Rename, delete, mkdir, chmod, dates: there and here. The first change in a folder waits for the answer, the next ones are sent in order.
- Every changed file remembers what was there when the change began (`Node.base`: size and date, or nothing). The upload looks at the remote file right before the rename: is it another one by then, both are kept and the local one goes up as `name.conflict-<time>`, a toast says so, and the name has the other machine's contents here too. A rename over a file hands its `base` on, and one of a file that is already uploaded looks first whether the one it replaces is still what was known when the rename arrived: the listing that the rename itself starts may be quicker.
- A folder there that takes no new files but whose files may be written: uploaded in place. Until it is done `base` is `HALF`, so a broken off one is repeated and not taken for somebody else's change.
- Servers whose rename doesn't replace (no `posix-rename@openssh.com`): the old file is put aside first, and put back if the second rename fails.
- Answers lost with the connection: those changes are sent again, in their order and before anything new (`repeatLost`), however long it takes until there is a connection. Deleting and making a file again can't end up in the wrong order. A rename first waits for the answers to changes that are about the same names (`answered`): repeated after it, a delete would hit what was moved there. What is unanswered when TAWC ends isn't repeated: a deleted file may be back then.
- A program that wrote without having asked (it was stopped between the answer and its open): found when it closes the file, and uploaded; under a conflict name if nobody can know what it was made on.
- Files on their way are in `journal`, with what they were made on, so they survive TAWC being killed: the next mount moves them to `kept/` first (the list is written before the files move) and puts them back. What can't be put back (no such folder any more and none can be made) stays there and counts as not uploaded. A file that a program was still writing when TAWC ended (or had closed less than those 0.4 s before), or that was closed but not on the disk yet when the device went off (`Saved`), never replaces the one there: it goes beside it as a conflict. Names that files had there before they were renamed here are in the journal as well, so a `.lock` or temporary file doesn't stay behind.
- Eject first stops changes, waits for what runs, and looks once more before it deletes the copies.

## The connection

The distro's own `ssh` runs by `TawcrootMethod.startInside`, outside of the distro's programs (it doesn't keep the distro busy), as `ssh <the tile's options> -T -s <machine> sftp`, and `Sftp` speaks version 3 over its stdin and stdout. Two of them per folder: one for short requests, one for large transfers.

- The tile's commands are free text. `FolderCommand` reads the options of both and makes the entry machine a `ProxyCommand` with `-W`, so the entry machine must allow forwarding; it sees neither files nor the end machine's password. A name that only the entry machine knows works, a key that lies there doesn't.
- Questions (password, an unknown machine's key) come through `SSH_ASKPASS`: a small script in a private folder passes them over two fifos. The tile's saved password answers the first time, then `FolderAskActivity` asks. What was typed stays in memory until nothing uses the tile any more. A question belongs to the window it appeared over (`SplitScreen.front`), so it is found again there, and closes when its connection attempt ends. Declining ends the attempt: for ssh it would be an empty password. Through an entry machine ssh gets no `ConnectTimeout` of its own, which would count the time it takes to type that one's password; TAWC's limit of 20 s doesn't run during a question.
- Keys of machines are checked against the distro's `known_hosts`, as in a terminal.

**Not built: an entry machine that forbids forwarding.** Possible by typing, as the SSH tile does it (tried in a lab with a menu, `sh`, `rbash` and forwarding turned off): log in there, type the tile's command, give the password, and at the end machine's prompt type ` stty raw -echo; printf 'tawc-%s-' go; exec /usr/lib/openssh/sftp-server` (`/usr/lib/ssh` on Arch, `/usr/libexec/openssh` on Fedora). After `tawc-go-` the terminal carries SFTP. The ssh here needs `-e none`, and each `~` after CR or LF must be doubled for the second one.

## The sidebar

gvfs takes disks from any program on the session bus with the interface `org.gtk.Private.RemoteVolumeMonitor`, named by a file in `/usr/share/gvfs/remote-volume-monitors/`. `FolderVolumes` is that program, on TAWC's own connection ([notifications.md](notifications.md)), and writes `tawc.monitor` while the distro has folders and gvfs. Programs read it when they start, so Files must be opened again after the first folder was added. Formats: gvfs' `monitor/proxy/dbus-interfaces.xml`.

`VolumeMount` and `MountUnmount` answer when done, and Files shows its spinner meanwhile. A declined question is `G_IO_ERROR_FAILED_HANDLED`, for which Files says nothing.

## Sync, export, deletion

- Synced with the tiles ([sync.md](sync.md)): items `folder:<id>` that name their tile by its sync key. Files aren't. A folder that is mounted or whose distro runs changes once it is closed.
- Binds and remote folders can only change while nothing of the distro runs (`WhenClosed`, [external-binds.md](external-binds.md)). At most 8 per distro.
- Exports have the setup, not the copies. The distro's storage page shows the copies apart.
- Deleting a distro drops what wasn't uploaded, after the question said so.

## Limits

- Searching for text inside files reads them all; on the other machine `grep -rl` is faster.
- A saved file is a new one there (other number, the login's user and group), so a hard link to it on the other machine keeps the old contents.
- No hard links, FIFOs or device files. Dates to the second. Extended attributes stay local. Locks count on this device only: no database that the other side uses at the same time.
- Copies within the folder go through the device.
- A program that just saved can't tell whether the upload worked; TAWC says when it didn't.
- Walking a tree for the first time costs about three round trips per folder.
- Other Android apps don't see it. Qt's file dialogs don't show the sidebar entry, the path works.
- The entry machine must allow TCP forwarding.

## Numbers

Emulator, 40 ms delay, 20 MB/s: 73 file operations as in a local folder but for hard links and FIFOs; `ls -l` of 3000 files 0.3 to 0.9 s, again 0.05 s; text search in 300 small files 2.4 s, again 1.2 s; 200 small files copied 0.2 s, deleted 0.1 s; a tree of 88 folders deleted in 0.6 s, 2.8 s if it wasn't looked at for a while; `diff -r` of it 0.34 s; `find` through 459 folders that weren't looked at for a while 3.4 s; 200 MB read at the line's speed, a jump in it 55 ms. tar, zip, 7z, git, rsync, sqlite, ffmpeg, mpv, LibreOffice, Files, Text Editor and eog were tried. Opening a folder takes two ways there and back and a small file two more, which is the least SFTP needs (`roundTrips`); in the lab it is three, because `adb reverse` holds a second small packet back until the first is acknowledged. Reading many small files one after another for the first time is therefore slow: 150 of them 13 s.

## Tests

- `FolderTreeTest` (against `FakeSftpServer`), `FolderCommandTest`, `FolderSyncTest`.
- tawcroot: `tests/hosted/test_remote.c`, `tests/integration/test_prod_remote.c` with `remote_app.c` in the app's place.
- By hand in the emulator: the debug build's actions `folder-tile`, `folder-set`, `folder-mount`, `folder-eject`, `folder-state` (`FolderActions.kt`) and an SSH server on the host, reached with `adb reverse`.
