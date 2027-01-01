# Session service

**A notification exists exactly when there is something in a rootfs to
lose, and it says what.** While it exists the process is a foreground
service: not cached, so no trim/LMK-first kill (which takes every guest
with it — they live in the app's cgroup), no cached-apps freezer, no Doze
firewall cutting guest network. When the last reason goes, service and
notification go. TAWC's own UI with nothing running shows nothing;
installs keep their own `InstallationService` notifications.

Code: `app/src/main/java/me/phie/tawc/session/`.

## Holds

`SessionHolds.acquire(reason): Hold` — process-wide, any thread;
`Hold.release()` is idempotent, `Hold.update(reason)` swaps what it
reports. The registry itself never touches Android (JVM-unit-tested);
`SessionService.install` (from `TawcApplication.onCreate`) gives it the
`startForegroundService` starter.

| Reason | Acquired | Released |
|---|---|---|
| `Terminal(distroId)` | `TerminalSessions.add` (a terminal window or tab opens) | `remove` / `removeAll` |
| `Command(label, distroId)` | around the process in `UserRootfsSession.startInside` (launcher headless launch, `RunCommandOp`, broker `RUNINSIDE`) | a waiter thread on process exit |
| `Compositor(windowCount, byDistro)` | `CompositorService`, when `nativeStartCompositor` spawned a thread | `onCompositorStopped` |
| `Remote(distroId, clients)` | `RemoteSession.start` (remote access, [remote-access.md](remote-access.md)); client count updated from the agent's status | the agent ending (Stop, TTL, failure, Exit, uninstall) |
| `Folders(distroId)` | a remote folder is mounted ([remote-folders.md](remote-folders.md)); "n remote folders mounted" in the distro's notification | it is ejected, a minute after nothing else runs in the distro at the latest |
| `ZeroTier(networks)` | a network is wanted; each with its text and the distros linked to it | the last one disconnected |

Terminal holds live in `TerminalSessions`, not the pane: sessions outlive it. An SSH window between two connections holds nothing. Command holds follow the `Process`, so no caller cooperates.

## Service

`SessionService`: FGS type `specialUse` (subtype `linux_session`; see "Microphone and camera" for two more),
`START_NOT_STICKY` (after a process kill every guest is dead, and a
sticky restart would call `startForeground` from the background).
`onCreate` is trivial on purpose: `startForegroundService` allows ~5 s to
reach `startForeground`. `onStartCommand` calls `startForeground` again
every time — each `startForegroundService` must be answered.

Start/stop is atomic with the registry: the service stops only through
`SessionHolds.serviceStopIfIdle()`, and an `acquire` that finds no live
service calls the starter, so a release-then-acquire race either keeps
the service or starts a new one.

Every acquire site normally runs while a TAWC activity is visible. The
debug broker without `--foreground-app` is the exception: Android 12+
throws `ForegroundServiceStartNotAllowedException`; it is logged once and
the spawn carries on unprotected (the next acquire retries).

**Syncthing** has a foreground service and notification of its own (notes/syncthing.md), so it takes no hold here and isn't a stray (it is a `GuestServices` entry). Its distro's Exit still stops it, giving it a few seconds to shut down first. A distro where only Syncthing runs has just that notification.

**Audio stack.** PipeWire and friends ([audio.md](audio.md)) start with the first user command or terminal and take no hold. When the last hold goes, the stray watch first calls `AudioStack.stopIfIdle()`, so the stack is gone before guests are counted and never shows up as background processes.

**Stray tail.** A `nohup`/`setsid` job outlives its tab and holds nothing. When a distro's last hold releases, the service runs `ProcessScanner.scan` off-thread, once more after 2 s, and shows what remains as "N background processes" in that distro's notification. It scans again every 15 s until none do, every 60 s while another distro is held anyway (an Exit triggers a scan at once). Only this tail state polls. The service stops when nothing is held and nothing is left in any distro.

**Notifications: one per distro** (1.72.0) with something running, titled "<distro> running", text e.g. "2 terminals, 1 paused · 3 windows, 2 paused" ([battery.md](battery.md)), "Running: htop", "3 background processes". Tap opens that distro's home on its last pane (`MainActivity.openIntent`). Channel `tawc_session` (the old `tawc_compositor` channel is deleted), low importance, ongoing.

- `SessionSummary.of` sorts the holds by distro. ZeroTier networks show in the notifications of the running distros linked to them, or of a linked one that isn't running. A display server without windows is named by no distro and keeps the last notification up for its second.
- "TAWC running" (`SessionSummary.OWN`) is left for what belongs to no distro: a network linked to none, a display server started by nothing known, processes of an uninstalled distro.
- A service has one foreground notification. It is one distro's (`carrier`, id `0x5e000000` and 24 bits of the id's hash; `startForeground` takes no tag); the others are plain ones. When the carrier's distro goes, the service moves to another's. Plain ones outlive a killed process, so they are removed when the app starts.
- Swiping a terminal's card hangs up its shell (`onTaskRemoved`, [terminal.md](terminal.md) "Swipe = closing the window"); what they leave behind shows as background processes.

Android 14+ lets the user swipe ongoing notifications away and offers apps no way to refuse. The notification's delete intent (`ACTION_REPOST`) starts the service again, which posts it back at once, so it stays while anything runs (1.46.3). Not every device allows the swipe: the Lenovo tablet has `persist.sysui.notification.ongoing_dismissal=false`, so the repost can only be tested elsewhere (the S23).

## Exit

**Closing one distro** (`DistroClose.close`; the notification's Exit, a bind change, a route-all network going away): Remote access ends, terminals hang up and their windows close, programs get SIGTERM (and SIGCONT, a paused one would not see it), Syncthing its own shutdown. After at most 5 s TAWC's helpers (audio stack, session bus) are stopped by their owners, which would restart them otherwise, and `killAllInRootfs` ends the rest. Then its remote folders are ejected, which may wait for uploads ("n files are still being uploaded" in the notification, [remote-folders.md](remote-folders.md)). The distro is marked in `DistroBusy` meanwhile, so nothing starts in it, and its notification says "Closing…" without buttons. The other distros go on.

- Launches of that distro are told first (`LaunchRegistry.ending`), so a program ended in its first seconds doesn't come back as "exited with code 143" in a window of its own.
- The audio stack is one for all distros ([audio.md](audio.md)): when the closed one ran it, it starts again in another distro in use.

**What distros share**: the display server, ZeroTier networks, tawcroot's helpers that keep SysV shared memory (nothing says whose they are), sync's waiting installs. `SessionExit.exit` leaves them while another distro has a notification or a Syncthing; only networks that no running distro uses are disconnected. The last distro's Exit goes on with `killEverything`, so there is no separate Exit for all.

**`SessionExit.killEverything`** (the last distro's Exit, "TAWC running"'s when no distro runs, the broker's `session-exit`): finishes every terminal session (tabs close through the normal `onSessionFinished` path), stops the compositor, and `ProcessScanner.killAllInRootfs` for every install, except installs that are not `READY` or have a live `install:`/`uninstall:` operation, whose processes belong to the installer. Holds are not force-released; each follows its own process down. The kill pass rescans (8 × 250 ms) for processes forked while dying, but stops once anything new acquires a hold (`SessionHolds.acquisitions`), so a program started right after Exit survives.

## Microphone and camera

`Capture` follows what Linux apps record: `AudioLink` (or `FifoBridge`) and `PhoneCamera` call `begin`/`end` around it. It does two things.

- **Asking.** Android's permission is requested when a Linux app first records, over whatever TAWC screen is in front (`Activity.requestPermissions`, no screen of its own), 0.5 s in, so a blip doesn't ask. A call asks for the microphone, then the camera (`CaptureAsks`, unit-tested: one question at a time, one per recording). The app gets silence or black frames meanwhile and the real thing within about half a second of the answer, without starting over. Android stops asking after the second "Don't allow"; the setting is then turned off with a toast, and ticking it in Settings leads to Android's own page. Closing the question without an answer is no refusal.
- **Staying on in the background.** While something records, `SessionService` adds the `microphone` and `camera` types to its `specialUse` one by calling `startForeground` again, and drops them 10 s after the recording ends (a call that reopens its microphone keeps it). Android 14+ throws `SecurityException` for a type it won't give; the service then carries on without and tries again when TAWC is on screen.

Android's green dot follows the open microphone or camera, not the types: with nothing recording there is none.

Measured on the Lenovo tablet (Android 14, 1.48.0, 2026-12-23), a 720p loopback call in Zen: Android's settings in front for 25 s 17 to 27 fps, screen off for 25 s 17 to 23 fps, both without a silent second or a lost packet (before: silence, and black frames at 10 fps). "Keep awake" pressed from the notification meanwhile changes nothing. Once the service has had the types, Android 14 gives them again in the background, so a recording that only starts there works too; newer versions weren't tried.

Galaxy S23 (Android 17, 1.60.5, 2026-12-26), launcher in front, battery setting "Optimized": camera 26 to 30 fps, microphone without a hole, a shared window 30 fps. With "Restricted" there the background gets none of it ([battery.md](battery.md), "Measured").

## Keep awake

The FGS keeps the process alive, not the CPU: screen off and unplugged,
the SoC suspends and every guest stops mid-syscall. Measured on the
OnePlus 9 (2026-09-28): a 1 s rootfs ticker went to bursts with 3–45 s
gaps and 79 kernel suspends over ~15 min. With the lock held: 0
suspends, no tick gap over 2 s, and 122/122 curls over Wi-Fi OK across ~21
min. USB-attached never suspends (`a600000.ssusb` and the charger hold
kernel wakeup sources), so measure unplugged: leave a ticker writing to a
file in the rootfs and read it back after replugging. Compare
`/sys/power/suspend_stats/success` (root) before and after.

Manual, off by default, Termux-style. Holding the CPU for an idle shell costs battery, and only the user knows whether the job matters. `SessionWake` holds the state (main thread only), one toggle per notification: the lock is held while any distro has it on, and a distro's own goes with its notification. Work can also hold the lock for its own length (`SessionWake.hold`/`release`; an Install apps run, notes/app-installer.md); the service follows `SessionWake.locked` (any toggle or hold), a notification's action its own toggle alone. While on, `SessionService` holds a non-reference-counted `PARTIAL_WAKE_LOCK` `tawc:session`, which also keeps the network up. There is no Wi-Fi lock (until 1.53.1 there was): Android applies `FULL_LOW_LATENCY` only in the foreground with the screen on, where it just costs power, and `FULL_HIGH_PERF` is a no-op from API 34. The lock never outlives the service, and each new service lifetime starts released. Nothing is persisted.

Toggle: a notification's second action ("Keep awake" / "Release wakelock"; the text gains "· awake"). The terminal's ⋮ menu that also had it is gone (1.6.0), and with it the offer to open the system's battery-optimization list.

## Debug surfaces

Broker actions `session-state` (one line per held reason),
`session-exit` (Exit of every distro at once) and `session-wake [--arg
wake=on|off]` (every notification's toggle; prints `held`, `released` or `unavailable`). Covered by
`lazy_compositor::test_session_holds_*` and
`test_session_wake_follows_toggle_and_exit`.

## Start/stop must share the main thread

`startForegroundService` obliges the service to call `startForeground`;
if the service is stopped with such a start unanswered, Android throws
`ForegroundServiceDidNotStartInTimeException` and kills the process —
every guest with it, i.e. the exact failure this service exists to
prevent. A start issued from another thread can land between "nothing is
held" and `stopSelf()`. So the starter always runs on the main thread
(posting if needed), and the stop path has no suspension point between
`serviceStopIfIdle` and `stopSelf()`. `SessionHolds` tracks the live
instance by token so a late `onDestroy` of the old instance cannot
unregister its successor. This bit once: a full integration run died at
the first command that raced the compositor's auto-stop releasing its
hold (`lazy_compositor::test_session_service_survives_hold_churn` is the
best-effort guard; it is timing-dependent and did not reproduce the crash
on its own).

## Measured (OnePlus 9, Android 14, 2026-09-20)

Before: a terminal-only session had no service at all; HOME then a few
other apps → `procState=16`, adj 910, and `am kill me.phie.tawc` took
every guest with it. About a minute after screen-off, light Doze's
`fw_dozable` chain cut all guest network (guests run as the app uid):
DNS-shaped failures, curl exit 6, unreproducible while watching because
the in-use terminal kept the screen on (at that time always; now only while something changes in it, [terminal.md](terminal.md)).

After, with a rootfs command running and the app behind three others:
`procState=4` (FGS), adj 50, `am kill` a no-op, a 1 s ticker unbroken. A
detached guest curl loop (held by the stray tail) through forced light
then deep idle, screen off: 48 requests, 0 failures, `procState=4`
throughout. Stray tail: "1 background process" while a `setsid sleep`
lived, service gone within 9 s of it exiting.

Emulator (API 36, where the cached-apps freezer is on): a backgrounded
ticker ran ~40 s with no gap over 2 s, `isFrozen=false`, `procState=4`.

Not measured: a `Terminal` hold specifically (needs the terminal UI; same
service either way), and swiping a `CompositorActivity` card with a
terminal alive.

An FGS is necessary but not always sufficient: a RESTRICTED standby
bucket, user "restrict battery usage", or an aggressive OEM ROM can still
cut the uid, and the app is not on the device-idle allowlist
(`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` is the lever). It does nothing
for the phantom-process killer or CPU sleep — see "Phantom process
killer" and "Keep awake" below.

## Phantom process killer

Android 12+ trims app-forked processes ("phantom processes") down to
`max_phantom_processes` — 32 on the OnePlus 9 (Android 14), and the cap
is **global across all apps**. tawcroot guests are plain children of the
app process, so every guest counts. No in-app fix exists: the app can't
raise its cap, and an FGS doesn't exempt it.

Measured 2026-08-11: 45 CPU-active guest children → 55 kills
(`ActivityManager: Killing PhantomProcessRecord {…}: Trimming phantom
processes`), whole session wiped. The first victim was the bash of an
*unrelated* terminal tab, and a `su` of another app (u0a247) also died.
So a heavy job in one tab can kill another, or another app.

It is intermittent: AMS only finds phantoms when `ProcessCpuTracker`
samples `/proc`, and only processes with measurable CPU. 60 idle `sleep`s
were never tracked; in a later run 45 busy children went untracked for
over a minute (`dumpsys activity processes`: zero `PhantomProcessRecord`).
`dumpsys cpuinfo` did not force a sweep. Expect "parallel build / package
upgrade fails *sometimes*".

User workarounds (unverified on the target; which sticks varies by
Android version, and `device_config` values reset on config sync or
reboot; Android 14+ also has the first as Developer options → "Disable
child process restrictions"):

```
adb shell settings put global settings_enable_monitor_phantom_procs false
adb shell device_config set_sync_disabled_for_tests persistent
adb shell device_config put activity_manager max_phantom_processes 2147483647
```
