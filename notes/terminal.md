# In-App Terminal

Interactive shells into a distro's rootfs, without the compositor/graphics stack. Every terminal is a window of its own (`terminal/TerminalActivity`, "Windows" below): the Terminal tile, SSH connections and `Terminal=true` tiles. Only what the home screen runs itself (Install apps, Uninstall, Upgrade packages) shows as a tab there, next to the apps tab (`DistroHome`, hosted by `MainActivity`; see android.md "Home screen"). Both draw with `terminal/TerminalPane`.

## Windows

Since 1.74.0; before, terminals were tabs of the home screen. A window of its own can have battery and display settings of its own, so terminals stay up (throttled) while programs' windows are paused, and one can be paused or left at full speed.

- **`TerminalWindow`** (process-wide, `TerminalWindows`) is what is open: its tile, name, icon, command and session. `TerminalActivity` only shows it and can go and come. The task is a document of its own (`tawc://terminal/<id>`, `documentLaunchMode="intoExisting"`, empty affinity), as for programs ([multi-activity.md](multi-activity.md)). The card in the recent apps has the tile's name and icon, never the title a program sets.
- **A tap on a tile that is open** brings its last used window forward (`TerminalWindows.bringForward`). "New window" in the long-press menu opens another.
- **No top bar, no tabs**: only the terminal and the row of keys.
- **Closing:** `exit` closes the window. Swiping its card away hangs up the shell (`TerminalSessions.hangUp`, below) and closes nothing else; Android may have dropped the Activity by then, so `SessionService.onTaskRemoved` does it as well. Exit and everything else that closes a distro take the windows too (`TerminalWindows.closeAll`), also those where nothing runs. Back leaves a window open.
- **Kept open** (`keepOpen`, "Keep the window open when it ends"): the window stays with all its output when the shell or connection ended, for whatever reason (`TerminalWindow.ended`). Enter closes a shell's window and connects an SSH one again; a tap on the tile only brings it forward. A `Terminal=true` program has no such choice: its output always stays until a key is pressed.
- **After TAWC was killed** a card left over closes when it is opened. One of an SSH connection connects again: its intent says which tile it is.
- **Battery:** a terminal window counts like a program's window, its shell being the program ([battery.md](battery.md) "Terminals").
- **Settings:** the tile's own, then the Terminal tile's (`tawc:term`), then the distro's, then the default. `EntryFields.term` (`TerminalChoices`: `keysBar`, on by default; `hideBars`, Android's bars, off; `keepScreenOn`, off; `keepOpen`, off) has only these two layers. Text size (`DisplaySettings.textScale`), minimum refresh rate and blur are with the display settings; without a text size the app-wide "Terminal scale" counts. An open window follows changes at once. Android's bars are also hidden while a keyboard and mouse are connected (since 1.80.0, on by default; [battery.md](battery.md) "Fullscreen with keyboard and mouse").
- Links in the guest, clipboard rules and the 60 Hz limit are those of the home's tabs.

## SSH connections

A tile that opens a terminal on another machine (`+` menu, New SSH connection). `EntryFields.ssh` (`SshTile`) has the commands as the user would type them:

```json
"ssh": { "command": "ssh me@box", "vpn": { "command": "ssh box", "entry": "ssh me@gate" }, "run": "screen -dr" }
```

- **Two ways** (`SshRoute`): `vpn` is used while the distro is on a VPN, decided as for websites (`WebApps.onVpn`), else the first. Without `vpn` it is always the first. The route is chosen when connecting; a VPN that comes or goes later never ends a session.
- **Entry machine** (`entry`, for either way): TAWC runs `ssh -t <entry> '<command as typed>'` (with "Then run" the second ssh gets `-t` and that as its command). It runs there, so that machine's host names and keys count. No tunnel, no bash and no other program: some entry machines have a plain `sh` and allow nothing but `ssh`. Only a command that isn't `ssh …` (an alias) goes through `bash -lic`.
- **An entry machine that takes no command with the login** (a menu, a shell without `-c`, a forced command that splits words) ends the connection at once. `EntryHop` tells by ssh's exit code, which is its own (255) only for ssh's own failures, and by nobody having pressed a key yet. TAWC then logs in again without a command and types it at the prompt, and keeps doing so for that machine until the app restarts. The output of the first attempt stays above. A logout ends at the entry machine's prompt then: when that is back below ssh's "Connection to … closed." TAWC hangs up, and the window closes as for a direct connection (`EntryHop.back`; "closed by remote host" above it counts as a lost connection). `ScreenLines` reads those lines; the terminal's own mark for a wrapped row can't be trusted alone, as it survives when the row is cleared and used again. After a failed login the prompt stays, with the reason above it.
- **Then run**: the command gets `trap : INT` in front and `exec "$SHELL" -l` behind, so its end and Ctrl+C both leave a shell on the machine.
- **Lost connections**: `-o ServerAliveInterval=30` for the ssh that runs here, unless the command or `~/.ssh/config` sets it. ssh ends with 255 when a connection failed or was lost; the window stays then, and Enter or a tap on the tile connects again. A shell may end with 255 too (an entry machine's after Ctrl+C at its prompt), so `SshEnd` also reads ssh's last lines: "Connection to … closed." without a loss above it is a logout. With the second ssh as the first one's command both have to say so, since the 255 may be the second one's. Any other end closes the window, unless "When it ends" says otherwise ("Windows"). A paused window answers nothing, so its server may hang up meanwhile: that is one reason why terminals are throttled in the background by default ([battery.md](battery.md) "Terminals").
- Without `/usr/bin/ssh` TAWC offers to install it, in the same window.
- The lock and the ZeroTier gate are asked again for every connection.
- `exec` is a plain fallback (the first way, no password) and `terminal` is true, so an older TAWC has a working terminal tile.

**Passwords.** TAWC types them (`PasswordTyper`), the distro needs no `sshpass`. The terminal's line settings (`nativeTtyMode`) tell whose prompt it is:

| tty | Means | A `password:` prompt gets |
|---|---|---|
| whole lines, no echo | the ssh here asks | the password of the first machine |
| raw | connected, so it is asked on the other side | the one of the machine behind it, if there is one |
| whole lines, echo | nothing asks | nothing |

- Each is typed at most once per connection. A wrong one: ssh asks again and the user types.
- None is typed after the login: the "Then run" part first sets the title `tawc-ssh-login`, and without it the first key pressed at anything but a question of ssh's ends the typing. So `su` or `sudo` never get one.
- The question about an unknown machine is the user's to answer.
- **At rest** in `<distros>/<id>/ssh-passwords.json` (`SshPasswords`), AES-GCM with a key in Android's keystore. Not in `launcher/entries.json`, which is part of an export: exports have no passwords.
- Each is saved with the way it was given for (`SshRoute.way`). A command changed on another device doesn't take the password to another machine, TAWC just stops typing it.
- Between devices they go encrypted with a passphrase: [sync.md](sync.md) "Passwords".

The command strings and the typing were checked with OpenSSH 10.6 in a Debian container (2026-12-29): six kinds of entry machine (bash, `sh` with only `ssh` in its PATH, `rbash`, two forced commands, a menu), one and two machines, wrong password, unknown machine, key login followed by `su`, `screen -dr` with detach, Ctrl+C, a cut connection, nobody there. On a device, by the user: a direct connection and one over a VPN through an entry machine that takes no command (1.74.8), and the window closing after a logout from either (1.75.2). **Not tested there yet**: the rest of these two sections.

## Termux terminal modules

The UI is termux's terminal widget, vendored as `deps/termux-app`
(pinned in `deps/deps.list`) and wired in unpatched as Gradle included
projects `:terminal-emulator` and `:terminal-view`
(`settings.gradle.kts` `projectDir` redirects; the dep is ensured at
settings-evaluation time because included projects must exist before
configuration):

- `terminal-emulator` — VT emulation plus a small JNI
  (`libtermux.so`, built by ndk-build during the app build) that opens
  the pty pair, forks, `setsid()`s, wires the slave to stdio, sets a
  caller-supplied env, and execs an arbitrary argv.
- `terminal-view` — `TerminalView`, a plain `android.view.View` with
  IME/scroll/selection/mouse-reporting handling.

Scrollback: upstream `onScreenUpdated()` snaps to the bottom on every
output chunk. `TerminalPane.screenUpdated()` wraps it through public
API to hold the viewport when scrolled back (`topRow -= scrollCounter`,
clamped to the transcript); input/paste snaps back to the bottom.
Rotation, font size and tab switches still reset to the bottom.

Font: bundled Hack v3.003 (`res/font/hack_regular.ttf`, from the upstream release zip) rather than
`Typeface.MONOSPACE`, whose OEM mapping may not be monospace (termux's
renderer then stretches mismatched glyphs per cell). Size is 13sp (so it
follows system font size) times the "Terminal scale" setting, or a window's own text size, reapplied
on resume. Pinch-zoom is disabled.

Screen: the shown terminal holds the screen on while something changes in it, and for 5 s after the last change (`ChangeHold`): a key, typed text, a paste, or output of its program. Then Android's own screen timeout runs. A silent program (`sleep`, a compile without output) counts as nothing changing, and so would a blinking cursor, which only redraws the view (`onTextChanged` isn't called). Output in another tab or behind another app doesn't hold it. A program that redraws by itself (`htop`, a clock) keeps the screen on. The hold is the window's own flag, not the view's ([launcher.md](launcher.md) "Keep screen on"), and ends with the pane.

Both modules are **Apache-2.0** (the explicit exception in termux-app's
`LICENSE.md`; they descend from jackpal's Android-Terminal-Emulator).
Termux packages/bootstrap are not involved at all; the shell is one
the distro itself ships (see "Spawn path").

The extra-keys row (ESC/TAB/CTRL/arrows above the IME) is termux's
`ExtraKeysView` + `TerminalExtraKeys`, cherry-picked from the
`termux-shared` module by the in-repo `:termux-extrakeys` shim
(`termux-extrakeys/build.gradle.kts`): it compiles just those classes
straight out of the vendored checkout (an include-filtered `srcDir`),
plus a local trimmed `ThemeUtils` stand-in so the rest of
termux-shared (Logger → guava, markwon, NDK code, ...) stays out of
the build. **License**: those classes are GPLv3-only, a deliberate
exception to the otherwise-MIT app (decided 2026-06; the repo sources
stay MIT, but distributed APKs are subject to GPLv3). Config is
termux's default double-row layout, inlined in `TerminalPane`;
held CTRL/ALT/SHIFT/FN flow through the `read*Key()`
`TerminalViewClient` callbacks, same as termux.

The rest of `termux-shared` and the GPLv3 `app` module are still not
built or shipped.

The modules read `minSdkVersion`/`targetSdkVersion`/`compileSdkVersion`/
`ndkVersion` from root `gradle.properties` (keys added there; keep in
sync with `app/build.gradle.kts`).

Known wart: `TerminalSession.wrapFileDescriptor` reflects on the
private `FileDescriptor.descriptor` field (greylisted hidden API).
Works on current Android; termux and UserLAnd ship the same code.

## Spawn path

`TawcrootMethod.ptyShellExec` builds the same tawcroot envelope as
`startInside` (binds, `env -i` rootfs env, `<shell> -l`) minus the
`setsid` prefix — the termux JNI setsid()s the child itself, which
keeps the rootfs-session invariant (rootfs-sessions.md) and makes the
shell the session leader of the pty, so job control/readline/curses
work (unlike the pipe-fed `RunCommandOp`/exec-broker paths). `TERM`/
`COLORTERM` are appended after the shared `RootfsEnv` map, which the
non-tty paths don't want.

Which shell: `RootShell.resolve` reads field 7 of the first `root`
line of `<rootfs>/etc/passwd`, so `chsh -s /usr/bin/zsh` inside the
rootfs is honoured (wmww/tawc#7). The rootfs is app-uid-owned under
tawcroot, so that's a plain host-side read; symlinks are followed
*within* the rootfs (an absolute `/usr/bin/zsh -> /usr/bin/zsh-5.9`
must not be read against the host's `/`). It falls back to the command
shell (below) whenever the answer isn't usable — no passwd file or `root` line,
empty field, or a shell that isn't an existing executable in the
rootfs (`chsh` to a since-uninstalled shell). `-l` is accepted by
bash, zsh, fish, dash and ksh alike. There is deliberately no app-side
shell setting: `chsh` already expresses it.

Only interactive shells switch. Every command spawn (command
sessions below, launcher Exec lines, install steps, `RunCommandOp`,
the exec broker, `rootfs-run.sh`) stays on `/bin/bash -lc`, because
Exec lines, the hold-open trailer and the install scripts all assume
POSIX-or-better syntax that fish doesn't speak. `RootShell.command`
picks `/bin/sh` instead in a rootfs without bash (custom imports such
as Alpine; installation.md "Custom distros"). `SHELL` in the
`RootfsEnv` map *is* the resolved shell on every tawcroot spawn, so
scripts and GUI terminals launched from the desktop open the same one.

`ShellDefaults`' prompt and cwd tab title are bash-only (they live in
`/root/.bashrc` + `/usr/lib/tawc/bashrc`), so a zsh/fish tab gets that
distro's own prompt and — with no OSC title arriving — a `Term <n>`
label. Configuring a non-bash prompt is the user's job. A shell that
exists but dies on startup closes its tab at once (the apps tab stays
usable, so the app never becomes unopenable). Every new shell dies the
same way, so the fix is outside the terminal: `scripts/rootfs-run.sh
'usermod -s /bin/bash root'` from a dev box, or reinstalling the
distro (`chsh` itself PAM-prompts once root's current shell isn't in
`/etc/shells`, so it can't undo a `chsh` to a bogus path).

tawcroot-only: chroot spawns via `su` (no pty fd to hand over) and
proot is dev-only, so terminals (the Terminal tile, SSH connections, the home `+` menu's Install apps and Upgrade packages) are gated on `Installation.method == tawcroot` + state READY; other installs get just the apps tab.

## Command sessions (launcher `Terminal=true` entries)

`EntryLauncher` opens `Terminal=true` launcher entries on tawcroot installs in a window ("Windows" above) with the entry's Exec line as `TerminalPane.CommandTab`. `ptyShellExec(command=…)` swaps `-l` for `-lc <command>`, still a login shell so profile env fires, matching `startInside`. The command gets a hold-open trailer (`HOLD_OPEN_TRAILER`: prints the exit code, waits for a key) so a short script's output doesn't vanish with the window: the session is still alive during `read`, so a keypress ends the shell and the normal way of closing runs. An SSH connection has none (`held = false`). proot/chroot entries keep the headless launch plus a logcat warn (debug-only methods).

In the home's tabs: the `+` menu's Upgrade packages opens its command (interactive `pacman -Syu`, `apt update && apt full-upgrade`, `xbps-install -Su`) directly through `DistroHome.openTerminal`; Install apps comes back through the `.CommandLaunch` alias of `MainActivity` with `EXTRA_APPS_RUN` (notes/app-installer.md), old Update packages pins with `EXTRA_COMMAND` and `EXTRA_LABEL`. `onCreate` consumes the extras (`removeExtra`; `savedInstanceState` means restore) so recreation doesn't respawn the command; a launch while the activity is alive lands in `onNewIntent` (`singleTask`) and opens a new tab. The tab is labelled with that name via `TerminalSession.mSessionName` until an OSC title arrives.

## Session model

`TerminalSessions` is a process-wide registry of installation id → `TerminalSession`s, those of windows and the ordered `tabs` of the home, each holding a `Reason.Terminal` (so a live shell keeps the session service and its notification up). Tabs are reattached (sessions, labels) after recreation or a distro switch. The registry is dumb bookkeeping (`@Synchronized`, JVM-unit-tested). `DistroHome` owns the tab policy and which tab is selected: plain activity state, carried across recreation in `onSaveInstanceState` and reset to the apps tab on a cold start, a distro switch or a finished install. One `TerminalView` (`TerminalPane`) shows the selected session via `attachSession()` (termux-app's multi-session pattern: it resets emulator state and `updateSize()`s, so background tabs keep a stale pty size until selected).

A terminal exists only once something opened it. Opening a tab selects it; selecting a terminal tab (including the neighbour picked below) pops the IME via `TerminalPane.show`, deferring to window focus on a cold start or `onNewIntent`; so does opening a window. Selecting the apps tab drops the IME unless the search field has focus.

## Lifecycle

When a tab of the home goes away (its shell exits or its × is tapped):

| What was selected | Other terminals left? | Result |
|---|---|---|
| This terminal | none | show the apps tab; the app stays open (closed the app until 1.27.5) |
| This terminal | some | select the right neighbour, else the left |
| Apps tab or another terminal | any | drop the tab; the selection stays |

A run started from the apps tab (Install apps, Uninstall, Upgrade packages from the `+` menu) returns to the apps tab instead, whatever other tabs are left, and the grid rescans (an app may have come or gone); one that goes away while the apps tab is selected rescans it too. The tab carries `CommandTab.backToApps`, kept per session in `TerminalSessions` so it survives activity recreation; the choice is `afterSelectedTabClosed` (`DistroHomeTabPolicyTest`). Pinned shortcuts (an old Update packages pin included), `Terminal=true` tiles and shells keep the table. Until 1.7.2 install and uninstall runs closed the app.

Command tabs keep the hold-open trailer, so they "exit" on the trailing keypress and then follow the table. `home_terminal::` covers each row, `terminal_windows::` the windows.

**Swipe = closing the window.** Only an explicit swipe of a card in the recent apps closes shells, like closing desktop terminal windows: a terminal window's card its own, TAWC's home its tabs (until 1.73.5 all terminals, which were tabs there). `SessionService.onTaskRemoved` (never called for system kills; the service is up while any terminal is) runs `TerminalSessions.hangUp`: SIGHUP to each shell (the pid is the shell: tawcroot is in-process), which hangs up its jobs as bash/zsh do on a pty hangup (this needs tawcroot's top-level SIGHUP reset: Android apps inherit it ignored); shells still up after 3 s are killed. `nohup`, `disown` and `setsid` children survive and keep the service up as the stray tail ([session-service.md](session-service.md)). Otherwise shells outlive the activity; the tile or the notification brings them back. Detached sessions get a `DetachedTerminalClient`, which drops their tab or window if they exit meanwhile.

Never `finishIfRunning()` a session no view has sized: its pid is 0
but it counts as running, and `kill(0, SIGKILL)` takes down the app's
own process group. `TerminalSession.kill()` guards that.

Tab labels are the session's xterm window title (OSC 0/2, parsed by
the vendored emulator, surfaced via `TerminalSession.getTitle()` /
`onTitleChanged`), and apps that set their own title (vim, htop, ssh)
show through while running. TAWC's shipped shell defaults
(`ShellDefaults`) set a cwd-only title (user@host carries no info —
always root@ the same host) by embedding the escape in PS1, which is
emitted after any distro PROMPT_COMMAND title each prompt, so it wins
by default yet stays user-overridable like the rest of the defaults
file. On rootfses without the defaults (pre-ShellDefaults installs,
or sourcing opted out) the label is whatever the distro sets: Arch's
`/etc/bash.bashrc` PROMPT_COMMAND gives `root@<hostname>:~` (needs
`USER`, which `RootfsEnv` sets — login(1) never runs to set it),
Debian-root sets nothing (its escape lives only in
`/etc/skel/.bashrc`). A title of exactly `~` (the cwd default at
home) is shown as `Term <n>` by tab position,
app-side, since the number must follow the index as tabs close.
Duplicate labels are fine (desktop terminals behave the same).
Verified on-device 2026-06-10. The `TerminalTabBar`
(`[≡][⊞][tabs…]` and the icons at the end) is the home's top row; ⊞ is the apps tab (icon,
no ×, same selection styling). With no terminal tabs it is just
`[≡] <distro>` and the icons on the window background; with tabs it is a fixed
dark palette (whichever tab is selected) matching the black terminal. The selected tab has a faint fill and a 2 dp accent
strip along its top. Title changes are applied after 150 ms of quiet:
Arch's `PROMPT_COMMAND` title (`root@<hostname>:~`) and ShellDefaults'
`~` can arrive in separate output chunks, and relabelling on each
flashed the long one on every new tab.

The compositor is *not* started or waited for. The Wayland/X11 env
vars are still set, so GUI apps launched from the terminal connect
only if a compositor session is already up; CLI work needs nothing.

## Running Android commands

`ando <cmd>` (installed in every rootfs at `/usr/local/bin/ando`) runs
a command as a plain Android process — useful from a terminal session
for `getprop`, `am`/`pm`, copying into shared storage, or `ando su -c
'…'` on rooted devices. Since the terminal child holds the real pty,
ando children inherit working tty semantics (no job control — the
rootfs shell owns the pty session). See [ando.md](ando.md).
