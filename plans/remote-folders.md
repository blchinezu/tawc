# Remote folders over SSH

Status: on hold (2026-12-30), nothing implemented. Explored with containers only, nothing tried on a device. Folders of other machines, set up per distro, shown as disks in Files' sidebar and usable by every program as a local folder.

## What the user wants

- Set up in the distro's settings: the machine, its folder, the local folder.
- Shown in Files' sidebar as disks. A tap mounts one and opens it, the eject icon unmounts it, as for real disks.
- The same ways to a machine as SSH tiles: direct or through an entry machine, and another way on VPN.
- TAWC asks for the fingerprint or password when a folder is mounted.
- To be used "as if it were local": open, edit, delete, copy, move, with any kind of file.

Decided (2026-12-30):

- "Always mount at start" is a choice per folder. Those are mounted when the distro starts, with one question for all of them. All others only when tapped in the sidebar, and they ask then.
- A dropped connection, or a change between LAN and VPN, reconnects without asking.
- Contents are transferred only when a program really reads them: never for listing, searching by name, renaming, moving within the folder or deleting.

## What is known

| Part | State |
|---|---|
| Entry machine that takes only typed `ssh` lines | works in the lab |
| Disks in the sidebar, tap, eject | works in the lab (Files 51, Debian sid) |
| Direct or VPN way, passwords, lock, sync | TAWC has it for SSH tiles |
| Remote files in a local folder | an idea, **not tried** |

### No sshfs

Android lets no app mount anything or open `/dev/fuse` without root (SELinux `neverallow` for `fuse_device`). So `sshfs` and gvfs' FUSE folder can't work, and TAWC has to provide the folder itself.

Files can mount `sftp://` itself (gvfs, no FUSE), with disk and eject icon, but without a local folder: programs that don't use GIO can't open its files. Not what is wanted, but useful as a test (below).

### The way through the entry machine

SFTP is a protocol between a client and `sftp-server`, a program of OpenSSH's server that reads and writes files on the end machine as the user logged in there. Nothing gets installed, no port is opened. Two ways to reach it, tried with six kinds of entry machines (a menu with a `> ` prompt, `sh` with only `ssh` in its PATH, `rbash`, two forced commands, forwarding turned off):

1. **`ssh -J entry box`** works with all but the last, since forwarding needs no shell there. Names known only to the entry machine's own ssh settings don't work with it, nor do keys that lie there.
2. **Typed, as the SSH tile does it**: log in to the entry machine, type the tile's command, give the password, and at the end machine's prompt type ` stty raw -echo; printf 'tawc-%s-' go; exec /usr/lib/openssh/sftp-server`. After `tawc-go-` the terminal carries SFTP. Tried with the menu, `sh`, `rbash`, bash and with forwarding turned off.
   - The ssh that runs here needs `-e none`. The second ssh reads `~` after a line end as its escape: double each `~` that follows CR or LF, or add `-e none` there too. Without either the connection breaks.
   - Paths: `/usr/lib/openssh` (Debian, Ubuntu), `/usr/lib/ssh` (Arch), `/usr/libexec/openssh` (Fedora).

4 MB made of all byte values and ssh's escapes came through unchanged both ways, 100 MB at 38 to 51 MB/s (one PC, no network). Reuse `EntryHop` and `PasswordTyper` ([notes/terminal.md](../notes/terminal.md) "SSH connections"). Plan: try 1, fall back to 2, and remember it per entry machine.

### The sidebar

gvfs takes disks from any program on the session bus with the interface `org.gtk.Private.RemoteVolumeMonitor` (object `/org/gtk/Private/RemoteVolumeMonitor`), announced by a `*.monitor` file in `/usr/share/gvfs/remote-volume-monitors/`:

```ini
[RemoteVolumeMonitor]
Name=TawcRemoteFolders
DBusName=me.phie.tawc.RemoteFolders
IsNative=false
```

- Each folder is a volume `(ssssssbbssa{ss}sa{sv})`; while mounted there is also a mount `(ssssssbsassa{sv})` whose root is the local folder's `file://` address. The formats are in gvfs' `monitor/proxy/dbus-interfaces.xml`.
- `VolumeMount` and `MountUnmount` answer only when done, so Files shows its spinner meanwhile. Signals: `MountAdded`, `MountRemoved`, `VolumeChanged`.
- TAWC is already a server on that bus (notifications, portal, IBus), so the app can answer itself, with no helper in the distro.
- With `GVFS_MONITOR_DIR` set for gvfsd, TAWC could keep the file in its share directory instead of the distro. It replaces the distro's directory (`gvfsmonitorimpl.c`), so gvfs' own monitors (udisks, phones, cameras) wouldn't start any more. They should find nothing in TAWC anyway; to be checked.

### The files (idea)

A new kind of bind in tawcroot. Its source is a cache folder in TAWC's private data, so the kernel answers most calls, and it is in place whether mounted or not, so running programs see mounting and ejecting without a restart (binds count from the next spawn, [notes/external-binds.md](../notes/external-binds.md)).

- **Listing and stat:** before a path below it is used, tawcroot asks TAWC, which lists the remote folder over SFTP and creates empty files with the right size, date and mode. Kept for a few seconds, then asked again.
- **Opening to read:** Android's `StorageManager.openProxyFileDescriptor` gives a real file descriptor whose reads TAWC answers, up to 128 KB each, so only what is read is transferred. SELinux allows apps getattr, read, append, write and map on it, but not open, lock or truncate. Small files may be fetched whole.
- **Opening to write:** the file is fetched, changed in the cache and uploaded after closing (inotify's `IN_CLOSE_WRITE`), under another name first and then renamed.
- **Rename, delete, mkdir:** on the remote machine first, then in the cache.
- **Lost connection:** TAWC keeps what isn't uploaded yet and sends it later. Eject waits for it.
- **Marked as remote:** GLib goes by the file system type in the mount table (`fuse.sshfs`), which tawcroot already rewrites. Files then makes no thumbnails there and searches no subfolders, unless set to "All locations".

Limits even if all goes well: searching for text inside files reads them all (on the remote machine it is faster: `grep -rl` in the SSH tile); changes made on the other side show only after a refresh; locks count on this device only; a poor place for databases and large code projects; other Android apps don't see it.

## Uncertainties

The files part, the largest and riskiest:

- Whether proxy file descriptors work on the S23 and the tablet when passed to a distro's programs, how fast they are, and how many can be open.
- Which programs trip over one that can't be locked, truncated or opened again through `/proc/self/fd`.
- Waiting for the network inside tawcroot's handler: must use the handoff for blocking calls, stay interruptible, and never hang a program for good.
- The cost for paths that aren't remote must stay zero.
- Speed with thousands of small files, and on a slow VPN.
- `st_dev`: GLib finds the mount by device number, and the cache has the rootfs' own. See also [disk-usage-binds.md](disk-usage-binds.md).
- A file changed on both sides: at least compare size and date before uploading and keep both.
- Android kills TAWC with uploads left: keep a list on disk and go on at the next start.
- Owners, modes, symlinks (also ones that lead out of the folder), odd file names.
- Copying within the remote machine: goes through the device unless the `copy-data` extension (OpenSSH 9.0 and newer) can be used.
- A program that writes into the folder while it isn't mounted must get an error, not write into the empty local folder.

The rest:

- How the user's real entry machine behaves: only an imitation was tried. Also whether it ends idle or long connections, and whether the end machine has `sftp-server`.
- An unknown machine's key and a wrong password need a dialog of TAWC's, as there is no terminal to answer in.
- When a folder can't be reached at distro start: the distro must open at once, the folder stays unmounted.
- Files 46 (Ubuntu 24.04) and Arch, Files as root on TAWC's bus, GTK's file dialogs (same source, should show them), Qt's dialogs (won't).
- Battery: an idle connection should close and come back on the next access.
- The cache: a size limit, left out of exports and shown apart in distro info.
- The SFTP connection must not count as a running program, or the distro never goes idle; Exit has to eject first.

## Questions for the user

1. Which way works through the real entry machine, and how fast? (test below)
2. When the distro itself is locked: does its unlocking also cover the folders mounted at start, or do they ask once more?
3. Delete the fetched files from the device at eject? Suggested: yes, or the lock means little.
4. "Always mount at start" off for new folders? Suggested: yes.
5. Sync the setup between devices, passwords encrypted, as for SSH tiles? Suggested: yes.
6. A read-only choice per folder, as for binds? Suggested: yes, off by default.
7. Take the machine from an existing SSH tile, or only fill the fields from it? Suggested: fill, as "Through an entry machine" does.

## Test for the user, not run yet

In TAWC's terminal, on VPN. `me@entry` and `me@box` stand for the logins of the SSH tile. All three worked in the lab.

**1. Through the entry machine by forwarding.** Passwords: entry machine, then end machine.

```sh
sftp -J me@entry me@box
```

At `sftp>`, one at a time; it works if `same` appears:

```
ls -l
!head -c 20M /dev/urandom > /tmp/t1
put /tmp/t1 tawc-test
get tawc-test /tmp/t2
!cmp /tmp/t1 /tmp/t2 && echo same
rm tawc-test
!rm /tmp/t1 /tmp/t2
bye
```

**2. Files' own mount, if 1 worked.** Debian and Ubuntu need `gvfs-backends`, Arch has it in `gvfs`. Add this to `~/.ssh/config`, exit the distro, open Files, Network, `sftp://me@tawc-test/home/me`. It asks twice with the same text: first the entry machine's password, then the end machine's.

```
Host tawc-test
  HostName box
  User me
  ProxyJump me@entry
```

**3. By hand as in the SSH tile, if 1 failed.** Needs `python3`. Save this as `/root/sftp-by-hand.py`:

```python
import os, pty, re, select, signal, sys, termios, threading, tty, fcntl
t = os.open("/dev/tty", os.O_RDWR)
pid, fd = pty.fork()
if pid == 0:
    os.execvp("ssh", ["ssh", "-tt", "-e", "none"] + sys.argv[1:])
fcntl.ioctl(fd, termios.TIOCSWINSZ, fcntl.ioctl(t, termios.TIOCGWINSZ, bytes(8)))
def send(f, d):
    while d: d = d[os.write(f, d):]
old = termios.tcgetattr(t); tty.setraw(t); seen = b""
try:
    while b"tawc-go-" not in seen:
        for f in select.select([t, fd], [], [])[0]:
            d = os.read(f, 4096)
            if f == t: send(fd, d)
            else: send(t, d.split(b"tawc-go-")[0]); seen = seen[-99:] + d
except OSError: sys.exit(1)
finally: termios.tcsetattr(t, termios.TCSANOW, old)
send(t, b"\r\n"); send(1, seen.split(b"tawc-go-", 1)[1])
def up():
    nl = False
    while d := os.read(0, 65536):
        send(fd, (b"~" if nl and d[:1] == b"~" else b"") + re.sub(rb"([\r\n])~", rb"\1~~", d))
        nl = d[-1:] in (b"\r", b"\n")
    os.kill(pid, signal.SIGHUP); os._exit(0)
threading.Thread(target=up, daemon=True).start()
try:
    while d := os.read(fd, 65536): send(1, d)
except OSError: pass
```

Start `sftp -D "python3 /root/sftp-by-hand.py me@entry"`, log in, type `ssh me@box`, log in, and paste at its prompt:

```sh
 stty raw -echo; printf 'tawc-%s-' go; for s in /usr/lib/openssh /usr/lib/ssh /usr/libexec/openssh; do [ -x $s/sftp-server ] && exec $s/sftp-server; done
```

`sftp>` appears; go on as in 1.

## Steps when it goes on

1. The user's test, then the questions above.
2. A prototype of the files part in the `Test` distro on a device the user names: proxy file descriptors first, then list, read and write over a direct connection. **Stop here if it isn't good enough**, and talk about it.
3. tawcroot's new bind with tests (kernel-like errors, blocked calls, no cost elsewhere).
4. SFTP and the connection in the app: both ways through an entry machine, reconnecting, uploads kept.
5. Sidebar, lock, mounting at start, eject, Exit.
6. The settings screen, dialogs for an unknown machine and a wrong password, sync, export.
7. Existing installs get the sidebar file by themselves; notes, README.

The lab scripts are in `tmp/work/sshfs/` (git-ignored): `ssh/bridge.py`, `ssh/drive.py`, `side/mon.py` (the sidebar entries) with their container scripts.
