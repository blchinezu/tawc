# Game controllers

Android game controllers show up in Linux apps as evdev joysticks at `/dev/input/event0` .. `event3`: SDL2/SDL3 games, `evtest` and libevdev see Xbox 360 pads as the kernel's xpad driver reports them. tawcroot answers the evdev API (`tawcroot/src/gamepad.c`); the app captures controller input and serves it (`app/src/main/java/me/phie/tawc/gamepad/`). tawcroot install method only.

Ported from taowen's fork (tawcroot `bee5ae2d` "Expose Android gamepads through virtual evdev devices" and fixes up to `1f43cf4a`, 2026-10 to 2026-12). Their broker lived in a separate app (ARLinux) and is not in the fork; TAWC's broker, the wire protocol details, the fd identification, the read-only bind and the stat/access/ioctl fidelity are TAWC's own. Status 2026-12-19: host tests pass; not yet run on a device.

## Shape

```text
controller -> CompositorActivity's view: KeyEvent, joystick MotionEvent
  -> Gamepads: slot state, evdev frames
  -> broker: abstract socket tawc-gamepad-<uid>-<slot>, one stream per open()
  -> tawcroot: device fd = that socket; 'E'/'j' ioctls trapped; read/poll native
Linux app: inotify + readdir /dev/input, open, EVIOCG*, read(struct input_event)
```

## App side

- Capture: `TawcSurfaceView.dispatchKeyEventPreIme` and `onGenericMotionEvent` offer every event to `Gamepads` first. Taken: gamepad buttons (`KEYCODE_BUTTON_*`) and D-pad keys from a controller, and its joystick MotionEvents. Taken events never reach the keyboard path or Android's fallbacks: with a controller, B is no longer Back and the D-pad and sticks are no longer arrow keys. `KEYCODE_BACK` itself and keyboards (their arrows too) are untouched.
- Controllers: `InputDevice`s that are not virtual and support `SOURCE_JOYSTICK`, or `SOURCE_GAMEPAD` without being an alphabetic keyboard (a keyboard with a few gamepad keys is no controller). On a controller that is also an alphabetic keyboard, D-pad keys stay arrows. Hot plug follows `InputManager.InputDeviceListener`; an unknown controller's first event also gets it a slot. Four slots, lowest free first; a fifth controller's input passes through as before.
- Markers: `<appData>/input/` (`AppPaths.gamepadDir`) holds `event<N>` while slot N has a controller, a sparse file with apparent size `0x54415743`, so tawcroot tells an fd on one from other files by size. Made after the slot is live, deleted on unplug, stale ones cleared at app start, all on one IO thread so they stay in order. `TawcrootMethod.bindSpecs` binds the dir read-only at `/dev/input`; `prepareSpawn` creates it (tawcroot exits 93 on a missing bind src).
- `RootfsEnv` sets `SDL_JOYSTICK_DISABLE_UDEV=1` (SDL2 env var, SDL3 hint of the same name): no udev runs in a rootfs, so SDL scans and inotify-watches `/dev/input` itself.
- Broker (`Gamepads`, Kotlin rather than the Rust compositor: input arrives in Kotlin, the compositor has no part in controllers, and the camera server set the pattern): four `LocalServerSocket`s on abstract names, one thread polling them. Peers must have the app's uid. A state query is answered on that thread; an open gets a writer thread with a 64-frame queue, so input capture never blocks. A reader that falls behind loses the queue and gets `SYN_DROPPED`, as from evdev. Unplug shuts the slot's streams down. Up to 16 streams per slot; dead ones are evicted at the next open.
- Logging: one line per plug and unplug, nothing per event. The debug `gamepad` action's `op=state` shows the slots.

## Protocol

Little-endian. One connection per `open()` (events) or per state query; the slot is the socket the client connected to.

- Client to server, 24 bytes: `u32 magic` 0x47435754 ("TWCG"), `u32 op, a, b`, 8 reserved bytes.
  - `HELLO` (0), first: `a` = version 1, `b` = mode, 0 state (answer STATE, close) or 1 events (STATE, then events).
  - `CLOCK` (1), on an event connection for `EVIOCSCLOCKID`: `a` = clock id (0 REALTIME, the default, 1 MONOTONIC, 7 BOOTTIME) for later event times.
  - Anything else on an event connection (an app writing to the device) is dropped.
- STATE, 128 bytes: `u32 magic, status` (0: a controller is in the slot, 1: none), `u32 buttons` (bit i = key i below), `s32 axes[8]` (in the axis order below), `u16 bustype, vendor, product, version`, `char name[64]` (NUL-terminated), 12 reserved bytes.
- Events: `struct input_event` in the 64-bit layout (24 bytes: `s64 sec, s64 usec, u16 type, u16 code, s32 value`), a frame per input change ending in `SYN_REPORT`, each frame one write, so a read never splits a record.

## Device model

| Android | Linux (xpad) |
|---|---|
| `BUTTON_A`, `B`, `X`, `Y` | `BTN_A` 0x130, `BTN_B`, `BTN_X` 0x133, `BTN_Y` (X is the left face button, as in xpad) |
| `BUTTON_L1`, `R1` | `BTN_TL`, `BTN_TR` |
| `BUTTON_SELECT`, `START`, `MODE` | `BTN_SELECT`, `BTN_START`, `BTN_MODE` |
| `BUTTON_THUMBL`, `THUMBR` | `BTN_THUMBL`, `BTN_THUMBR` 0x13e |
| `AXIS_X`, `AXIS_Y` | `ABS_X`, `ABS_Y`, -32768..32767 (fuzz 16, flat 128) |
| `AXIS_Z`, `AXIS_RZ` (right stick) | `ABS_RX`, `ABS_RY`, the same range |
| `AXIS_LTRIGGER` or `AXIS_BRAKE`, `BUTTON_L2` | `ABS_Z`, 0..255 |
| `AXIS_RTRIGGER` or `AXIS_GAS`, `BUTTON_R2` | `ABS_RZ`, 0..255 |
| `AXIS_HAT_X`/`Y`, else the D-pad keys | `ABS_HAT0X`/`Y`, -1..1 |

- Bit and axis order on the wire: the rows above (`PadLayout.BUTTONS`/`AXES`, `g_keys`/`g_axes` in gamepad.c).
- A pad with no trigger axes but `AXIS_RX`/`RY` (a generic HID pad Android has no key layout for) is read in xpad's raw layout: right stick on RX/RY, triggers on Z/RZ (rescaled when centred).
- `BUTTON_C`, `Z` and `BUTTON_1` .. `16` are taken but have no Linux button.
- Identity from STATE: USB 045e:028e version 0x0114, so SDL's built-in Xbox 360 mapping applies; the name is the Android device's (printable ASCII).
- Node: char 13:(192+N), outside the legacy evdev minors (64..95) so nothing maps it onto Android's own input devices in the bound `/sys`; mode 0660; a fixed inode per slot.

## tawcroot side

- On only while a bind is mounted at exactly `/dev/input` (`tawcroot_view_bind_src_fd`). `tawcroot_gamepad_on` records it at dispatch init (binds come first, in an exec'd image too); without it every hook returns after one load and no ioctl traps. With it, ordinary files and fds pay no syscall either: opens and path stats compare the last name, fd stats the file type and size.
- `open` of a path whose last component is `event0` .. `event3`: one READ-intent translation, so a device on the RO bind opens for writing (SDL tries `O_RDWR` first); when it lands on the bind, connect to the slot's broker (non-blocking connect, the answer within 1 s). No broker, or no controller: the path resolves as before (`ENOENT` without a marker). `O_PATH`/`O_DIRECTORY` reach the marker. `O_CREAT|O_EXCL` is `EEXIST`. `O_NONBLOCK` and `O_CLOEXEC` carry over.
- A device fd is the socket, recognised by its peer's name (`getpeername`), so there is no per-process table: `dup`, `fork`, `exec` and `SCM_RIGHTS` all keep working.
- `stat`/`lstat`/`statx` of a marker, and `fstat`/`statx` of a device fd or of an fd on a marker (`O_PATH`; also once unplugged, " (deleted)"), read as the char device, all with the same dev and inode. Only sockets (a `getpeername`) and marker-sized files (a readlink) pay anything.
- `access(W_OK)` of a node succeeds despite the RO bind.
- `ioctl` traps for types `'E'` and `'j'` only, and only with the bind (two more filter predicates; `TAWCROOT_TRAP_PREDS` is 16 now). On a device fd, joydev's `'j'` (SDL's `JSIOCGNAME` probe) is `EINVAL` like evdev's answer; the bare socket would answer `ENOTTY`, or on Android likely an SELinux ioctl denial. `'E'` mirrors `evdev_do_ioctl`: `VERSION`, `ID`, `NAME`/`PHYS` (with `str_to_user`'s truncation), `UNIQ` `ENOENT`, `GBIT` (the kernel's per-type lengths), `GKEY`, `GABS` (zeros for an axis the pad lacks), `PROP`/`LED`/`SND`/`SW` zeros, `GRAB` a no-op, `REVOKE` a shutdown, `SCLOCKID` a CLOCK request, `REP`/force feedback `ENOSYS`, keycodes, masks and `MTSLOTS` `EINVAL`, `SABS` accepted and ignored. `ID`, `NAME`, `KEY` and `ABS` first take a state round trip; then a zero-timeout poll for hangup makes every ioctl on an unplugged or revoked device `ENODEV`, so an old reader never sees the next pad in its slot.
- `read`, `poll`, `epoll`, `close`: native. Blocking: only the broker round trips, bounded by 1 s (`test_blocking_audit`).

## Gaps

- No rumble, LEDs or motion sensors.
- `getdents` types the nodes `DT_REG` (stat says char device).
- `/proc/self/fd/N` of a device fd reads `socket:[...]`.
- Reads after unplug return 0 (EOF) where evdev gives `ENODEV`; SDL drops the device on the marker's `IN_DELETE` instead.
- No joydev (`/dev/input/js*`): Firefox's and Chromium's Gamepad API go through udev and joydev, so browsers see no pads.
- Controllers reach Linux only while a TAWC window (a `CompositorActivity`) has focus; SDL ignores background input by default anyway.
- proot and chroot (debug-only methods): no bind, no emulation.

## Testing

- Host: `tawcroot/test.sh --host 'hosted_gamepad.*'` runs the handlers against a fake broker (stat, open, ioctls, events, unplug, revoke, `O_PATH` markers, other fds untouched); `filter_ioctl_traps_only_handled_cmds` and `no_unlisted_blocking_raw_syscalls` cover the filter and the waits. App: `PadLayoutTest` (wire format, mapping), `TawcrootBindSpecsTest` (the bind).
- Device without a controller: the debug `gamepad` broker action (`app/src/debug/.../dev/GamepadActions.kt`, notes/exec-broker.md) adds a synthetic controller and sends its events down the same view path as real ones when a Linux window has focus (`via=activity`), else straight into `Gamepads` (`via=direct`):

```sh
scripts/tawc-exec.sh --action gamepad --arg op=connect               # id=-1000 slot=0
scripts/rootfs-run.sh 'ls -l /dev/input; evtest /dev/input/event0'   # in another shell
scripts/tawc-exec.sh --action gamepad --arg op=button --arg button=a --arg action=down
scripts/tawc-exec.sh --action gamepad --arg op=axis --arg x=0.5 --arg hat_y=-1 --arg rtrigger=1
scripts/tawc-exec.sh --action gamepad --arg op=state
scripts/tawc-exec.sh --action gamepad --arg op=disconnect
```

- With a real controller and an SDL game: plug it in with a Linux window open; `adb logcat -s tawc` shows `gamepads: <name> is event0`. In the rootfs, `evtest`, then an SDL2 check such as `python3 -c 'import pygame; pygame.init(); print([pygame.joystick.Joystick(i).get_name() for i in range(pygame.joystick.get_count())])'` or a game's controller settings (SuperTuxKart).
