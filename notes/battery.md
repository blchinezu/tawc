# Battery: slowing down, pausing and closing apps

Linux programs keep working when nobody looks at them: a browser with a busy page used half a core in the background. TAWC slows down, pauses or closes them, as chosen per distro and per app. The same screen has each app's resolution and GUI scale.

Code: `app/src/main/java/me/phie/tawc/battery/` decides, `compositor/src/app_control.rs` and `app_group.rs` act.

## Settings

Settings, the distro's card, Battery and display; for one app: long-press it, Edit, Battery and display. An app's choices win over its distro's. There are no built-in exceptions for any app: the user makes them.

| Setting | Options | Default |
|---|---|---|
| On screen | normal, throttled | normal |
| In the background (after 10 s) | normal, throttled, pause | pause |
| After X minutes in the background | no change, throttled, pause, close | close, X = 30 |
| Force close | on, off | off |
| Only while on battery | on, off | off |
| Resolution | 50% to 100% | 100% |
| GUI scale | 0.5 to 4.0 | the app-wide one in Settings |

Stored in `Installation.battery`/`display` and `EntryFields.battery`/`display`. A missing field means the default, so existing installs need no migration. Off in test mode (`Settings.batterySaving`), and only for tawcroot installs.

- **Throttled on screen:** slow cores, nice 19, half the display's frame rate (`TawcState::frame_limits` holds every second frame callback, and the Activity asks Android for half the refresh rate, which not every device follows).
- **Throttled in the background:** slow cores, nice 19, and running 0.3 s in every 3 s.
- **Pause:** SIGSTOP. No CPU use at all, but no messages or notifications either.
- **Close:** asks the windows to close, like swiping the card away. After 30 s an app that is still there (unsaved work) is paused again with its question. With Force close: SIGTERM, 5 s later SIGKILL, also for what an app without windows leaves running. Without it such a leftover goes on, shown as "Running: ...".

## Rules

- **Background** means that Android shows none of the app's windows (`CompositorActivity` stopped). An app beside another one in split screen is on screen, focused or not.
- **Left alone** (no slices, pause or close): while the microphone or a camera is in use, while sound plays (and 60 s after either; a stream that has been silent for 10 s is no sound, [audio.md](audio.md)), while a window or the screen is shared, while the app downloads or installs something. Whose call or sound it is isn't known, so it holds for every app, except those already paused: they can't be the ones. A share does wake them.
- **Downloads and installs** are recognised by the files the app has open right before it would be paused or closed (`app_group::is_busy_file`: `*.part`, `*.crdownload`, `*.opdownload`, the locks of dpkg, apt and pacman), then again every 30 s while there is one. Uploads can't be seen this way.
- **Apps with a sound device** (Easy Effects), recognised by the PipeWire device they offer (`SoundDevices`): slow cores and low priority only while other apps run, since pausing one stops everybody's sound. They close 60 s after the last other app. Without its window one goes on in the background (Easy Effects' service mode), so it is followed there too (`AppPower.windowless`), whoever closed the window, and ended with SIGTERM: it has nothing to ask or to lose. PipeWire is asked about every app that has its library loaded (a browser after its first screen share, too); without an answer the app counts as a device and PipeWire is asked again 30 s later.
- **Never touched:** a program with a terminal in its session (so also an editor with a terminal open), Syncthing, TAWC's own services.
- **Keep awake** in the notification only holds the CPU and Wi-Fi locks ([session-service.md](session-service.md)). Apps in the background are paused all the same (user decision, 2026-12-23).
- **Timers** stand still while the device sleeps; nothing here wakes it. Idle time is elapsed real time, so an app can be due right after a wake-up: closing waits another 5 s in case the user is coming back.

## What is one app

The processes of a window's session (the launch's `setsid`) plus the descendants of the window's process. Programs started by the session bus live in the bus's session, where only their own process tree counts. Overlapping groups are one app: Files and the LibreOffice it opened are paused together, and only when neither is on screen.

## Waking a paused app

A stopped process answers nobody, so whoever needs it wakes it (`AppPower.wake`); it then runs until it has been idle for 10 s again.

- **Its window comes up:** `onStart`. Also before a close, a notification tap and SIGTERM.
- **A second copy starts** (`zen <link>`, which hands the link over to the first): a `FileObserver` on the app's program files sees it open them. An apt run wakes every paused app this way, for 10 s: TAWC's `tawc-allow-root` hook reads each program.
- **A call on the session bus** (Show in folder): a second bus connection as a monitor for calls to the app (`SessionBus.watchCalls`).
- **A paste of what it copied:** smithay's `client_selection_requested` hook. X11 programs paste straight from each other, which TAWC can't see, so the X11 owner of the clipboard runs while another X11 window is on screen.
- **TAWC starts after a crash:** `nativeResumeLeftovers`.

Events for a paused Wayland client pile up in its socket, and wayland-backend drops a client whose socket is full. `event_loop::roomy_socket` gives each one 4 MB.

## Resolution and GUI scale

Each host has its own scale (`scale::WindowScale`). The Activity gives its Surface fewer pixels (`SurfaceHolder.setFixedSize`) and Android scales the picture up; the compositor draws with `gui * resolution`, so the logical size, and with it the size of everything, stays the same. Input arrives in screen pixels and uses the GUI scale alone, as does the pointer icon. A change applies to open windows.

- The one `wl_output` carries the scale of the window in front. Programs that only know whole scales draw at the next higher one, so for them the resolution goes in steps.
- A running X11 app has its picture scaled after a change: right size, but its own drawing changes only when it is started again.
- Xwayland has one scale for all its windows, and most X11 programs read it once, when they start. It is therefore set from the app being launched, and stays while X11 windows are open. Another X11 app beside them has the right size but is drawn at the first one's resolution. One started from a terminal gets the app-wide GUI scale.

## Measured

| Zen with a busy page | CPU, share of one core |
|---|---|
| Fullscreen, in front | 93 to 99% |
| Background, normal | 51% |
| Background, 1 s in 10 s | 6 to 8%, messages up to 8 s late |
| Background, 0.3 s in 3 s | 8%, messages about 1 s late |
| Background, 0.1 s in 1 s | 18% |
| Background, paused | 0% |
| Wikipedia, background, normal | 2% |

- A live connection survived 30 s of slices and a 22 s pause; waiting messages arrived on resume. A longer pause depends on the site's own timeout.
- Fixed work takes 4.7 times longer on the slow cores at low priority; a simple page in front still ran at 115 to 120 frames per second.
- Looking once at an app's open files (12 to 16 processes, 650 to 790 files) takes 11 to 25 ms. It showed a Zen download (`*.part`) and a held dpkg lock (`lock-frontend`, held by a test program). Chromium's `*.crdownload` works too; pacman's `db.lck` is untested. Uploads can't be seen this way.
- Easy Effects, a 4 s tone from another app: all of it gets through on slow cores at low priority, 0.4 s with 0.3 s in 3 s, none while paused (the player hangs). Ending the slices when sound arrives still loses the first 2 to 5 s. Idle it uses 0% CPU.

**Split screen, Zen visible without focus, Calculator focused:**

| Zen | What it looks like |
|---|---|
| Normal | 120 frames per second, 91% of a core |
| Slow cores, low priority | 120 frames per second |
| + 0.3 s in 3 s | 17 to 36 frames per 3 s, then frozen for 2.7 s: unusable |
| Paused | frozen picture; a tap does nothing until resumed (then it arrives); moving the divider leaves black and grey areas until resumed |

Hence "visible is foreground". Pause and slices never apply to a visible window.

**Long pauses (2026-12-23, tablet):** Firefox, Chromium and Zen came back after 20 to 33 minutes with the same processes, and the page's live connection was up again within 5 to 8 s.

**In use, others paused (2026-12-23, tablet, `Test`, close after 1 minute):** a mock WebRTC call in Zen from the home screen kept 50 sound packets and about 20 camera frames per second for its whole length, then Zen closed 60 s later; sharing a paused window or the Android screen kept 13 to 29 frames per second; an app running `apt-get install` ran until it was done. Files beside them stayed paused, except during a share.

**Battery (2026-12-23, tablet unplugged, fixed brightness, 1.48.12).** Average of the battery's own readings; ranges are over the runs. Busy page: a worker and timers, no network, 42% of a core in the background.

| Zen in the background | Screen on, Android's home (3 runs of 60 s) | Screen off (2 runs of 6 min, charge counter in 1 mAh steps) |
|---|---|---|
| Normal | 1.51 W (1.47 to 1.53) | 0.26 W (both) |
| Throttled | 1.44 W (1.37 to 1.53) | 0.24 W (0.21 to 0.26) |
| Paused | 1.44 W (1.39 to 1.49) | 0.19 W (0.17 to 0.21) |
| Closed | 1.47 W (1.43 to 1.50) | 0.19 W (0.17 to 0.21) |

| Zen in front | Page scrolling all the time (3 runs of 60 s) | Still page (2 runs) |
|---|---|---|
| Normal, 100% | 3.10 W (3.07 to 3.15) | 2.00 W |
| Throttled | 2.60 W (2.57 to 2.62) | 1.99 W |
| 50% resolution | 2.81 W (2.78 to 2.84) | 2.00 W |

- A still window withdraws its request for the display's fastest rate ([rendering.md](rendering.md) "Refresh rate"). Checked on the tablet: the request is back right after a tap and gone again within 4 s. No saving there, its own setting keeps the panel at 120 Hz. On the S23 (checked 2026-12-23) the request is gone 1.0 to 1.4 s after the last motion and back on touch, but Android keeps its 120 Hz mode for any still screen, Settings too; what the panel itself saves can't be seen from outside.
- Pausing saves about 0.06 W either way: within the noise with the screen on, about a quarter of the use with it off. Closing saves nothing measurable on top.
- In front, both settings save only while something moves: throttled 16%, 50% resolution 9%. The test page moved a fixed step per frame, so throttled it also scrolled at half the speed.
- Screen-off segments include up to a few seconds of lit screen, the same for all states.
- Method: `current_now` every second (works only unplugged), equal interleaved segments, no adb traffic meanwhile. Under about 0.05 W nothing can be shown this way.
