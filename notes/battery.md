# Battery: slowing down, pausing and closing apps

Linux programs keep working when nobody looks at them: a browser with a busy page used half a core in the background. TAWC slows down, pauses or closes them, as chosen per distro and per app. The same screen has each app's resolution, GUI scale, minimum refresh rate and blur in recent apps.

Code: `app/src/main/java/me/phie/tawc/battery/` decides, `compositor/src/app_control.rs` and `app_group.rs` act.

## Settings

Settings, the distro's card, Battery and display; for one app: long-press it, Edit, Battery and display. For each setting on its own the first choice counts: the app's, for a website tile its browser's, the distro's, the default. (The browser's since 1.69.0; the website's screen says "Zen Browser default" instead of "Distro default". It is the browser the site was opened in, `WebApps.followed`.) So one chat site can be throttled while everything else is paused. There are no built-in exceptions for any app: the user makes them.

| Setting | Options | Default |
|---|---|---|
| On screen | normal, throttled | normal |
| In the background (after 10 s) | normal, throttled, pause | pause; terminals throttled |
| After X minutes in the background | no change, throttled, pause, close | close, X = 60 (30 until 1.54.2); terminals no change |
| Force close | on, off | off |
| Only while on battery | on, off | off |
| Resolution | 50% to 100% | 100% |
| Minimum refresh rate (since 1.58.0) | the display's rates | 24 Hz (since 1.58.2, before its slowest) |
| GUI scale, main screen | automatic, 0.5 to 4.0 | the app-wide one in Settings |
| GUI scale, main screen with keyboard and mouse (since 1.78.0) | one step smaller, off, 0.5 to 4.0 | the app-wide one in Settings, which is one step smaller (off until 1.79.1) |
| GUI scale, external display (since 1.61.0) | automatic, 0.5 to 4.0 | the app-wide one in Settings |
| Fullscreen with keyboard and mouse (since 1.80.0) | off, hide Android bars, like F11 | the app-wide one in Settings, which is like F11 |
| Blur in recent apps (since 1.60.0) | on, off | off |

A distro's choice that equals the default isn't saved, so it follows a new default. Before 1.54.4 it was: a distro's saved 30 minutes without the `picked` mark counts as the default (`Installation.fromJson`). An app's own 30 minutes stay, there "Default" is a separate item.

Stored in `Installation.battery`/`display` and `EntryFields.battery`/`display`. A missing field means the default. Off in test mode (`Settings.batterySaving`), and only for tawcroot installs.

- **Minimum refresh rate:** `DisplaySettings.minRate` in Hz. The display goes no slower for a window where little moves ([rendering.md](rendering.md) "Refresh rate"). A distro's also counts for its terminals and app list. A rate the display doesn't have (chosen on another one, or the default 24) means the next faster one. Nothing is stored for a distro on the default, so a new default reaches it; 10 Hz is a stored choice. An open window follows at once. Not shown below Android 11 and on displays with one rate.
- **Throttled on screen:** slow cores, nice 19, half the display's frame rate (`TawcState::frame_limits` holds every second frame callback, and the Activity asks Android for half the refresh rate, which not every device follows).
- **Throttled in the background:** slow cores, nice 19, and running 0.3 s in every 3 s.
- **Pause:** SIGSTOP. No CPU use at all, but no messages or notifications either.
- **Close:** asks the windows to close, but unlike a card that is swiped away (notes/multi-activity.md "Lifecycle") they may ask back. Zen with several windows brings them all back (notes/firefox.md "Zen's window sync"). After 30 s an app that is still there (unsaved work) is paused again with its question. With Force close: SIGTERM, 5 s later SIGKILL, also for what an app without windows leaves running. Without it such a leftover goes on, shown as "Running: ...".

## Rules

- **Background** means that Android shows none of the app's windows (`CompositorActivity` stopped). An app beside another one in split screen is on screen, focused or not.
- **Windows of one browser** each count on their own in Firefox and Zen ("Single windows of a browser" below); any other app is on screen as long as one of its windows is.
- **Left alone** (no slices, pause or close): while the microphone or a camera is in use, while sound plays (and 60 s after either; a stream that has been silent for 10 s is no sound, [audio.md](audio.md)), while a window or the screen is shared, while the app downloads or installs something. Whose call or sound it is isn't known, so it holds for every app, except those already paused: they can't be the ones. A share does wake them.
- **Downloads and installs** are recognised by the files the app has open right before it would be paused or closed (`app_group::is_busy_file`: `*.part`, `*.crdownload`, `*.opdownload`, the locks of dpkg, apt and pacman), then again every 30 s while there is one. Uploads can't be seen this way.
- **Apps with a sound device** (Easy Effects), recognised by the PipeWire device they offer (`SoundDevices`): slow cores and low priority only while other apps run, since pausing one stops everybody's sound. They close 60 s after the last other app. Without its window one goes on in the background (Easy Effects' service mode), so it is followed there too (`AppPower.windowless`), whoever closed the window, and ended with SIGTERM: it has nothing to ask or to lose. PipeWire is asked about every app that has its library loaded (a browser after its first screen share, too); without an answer the app counts as a device and PipeWire is asked again 30 s later. Its "no" is believed for 10 minutes, as long as the app has no new process: asking starts `pw-dump` in the distro, and a browser is paused many times a day.
- **Never touched:** a program with a terminal in its session that isn't TAWC's own (so also an editor with a terminal open), what runs in the home screen's tabs (installs, upgrades), Syncthing, TAWC's own services.
- **Keep awake** in the notification only holds the CPU lock ([session-service.md](session-service.md)). Apps in the background are paused all the same (user decision, 2026-12-23).
- **Timers** stand still while the device sleeps; nothing here wakes it. Idle time is elapsed real time, so an app can be due right after a wake-up: closing waits another 5 s in case the user is coming back.

## What is one app

The processes of a window's session (the launch's `setsid`) plus the descendants of the window's process. Programs started by the session bus live in the bus's session, where only their own process tree counts. Overlapping groups are one app: Files and the LibreOffice it opened are paused together, and only when neither is on screen.

## Terminals

Since 1.74.0 a terminal window ([terminal.md](terminal.md) "Windows") is followed like a program's window, its shell being the program (`AppPower.terminalsChanged`, `Window.terminal`). Before, terminals were never touched. By default they are throttled in the background and never closed (`BatterySettings.TERMINAL`; user decision, 2026-12-29), so that connections stay up and work goes on, if slowly: stopped 2.7 s of every 3. Checked with an idle ssh and a server that drops clients after 8 s of silence: alive after 45 s throttled, gone after 45 s paused (Debian container).

- **Its settings** are those of its tile, then the Terminal tile's, then for the background the default above, whatever the distro has; the rest follows the distro. So pausing chosen for the Terminal tile pauses SSH connections too, unless their tile says otherwise. The page has the text size there instead of resolution and GUI scale.
- **Programs with windows started from a terminal** are one app with it: on screen as long as one of them is. When they are closed, the windows go first, as they may have a question, and the terminal after them.
- **What a closed terminal left behind** (`nohup`, `setsid`) was meant to outlive it and is left alone.
- **Order of the signals** (`app_group::parents_first`): a shell stops before its children and they go on before it. The other way round it would see its job stop and take the terminal back ("Stopped"). A signal takes a moment to work, so a program is stopped only once its shell stands still (`has_stopped`); a shell that gets no core within 250 ms, four times over, leaves the program running until the next time. Without that wait bash lost its program after 2 to 170 rounds of stop and go; with it bash, zsh and fish kept theirs for 18,000 rounds, also on a busy core (Debian container, 2026-12-29). A job the user stopped with Ctrl+Z stays stopped (`is_stopped_job`).
- Half the refresh rate on screen doesn't apply: a terminal draws only when something changes.
- The notification counts paused terminals and windows separately.
- Not tested on a device yet.

## Single windows of a browser

Since 1.69.0, Firefox and Zen. All their windows, website tiles included, share one main process (network, drawing, tabs, profile), but every site has a process of its own. So the pages of a hidden window can stand still while another window of the same browser is used. Chromium stays one thing.

**Who tells:** only the browser knows which process shows what. TAWC's code in its `tawc.cfg` (`FirefoxDefaults.PAGES`) connects to `share/browser.sock` (`BrowserLink`) and sends a line of JSON whenever something changed: its windows (number, website tile id, whether it noticed that it is hidden), and for each page or frame the window, process id, browsing context group, a number for its origin, and whether its tab has sound, a call, a camera, a microphone or a floating video. No addresses. A browser that says nothing, or has one window, is one app as before; with one window it only says whether a page is in use.

**Who decides:** `BrowserPages` (pure) and the "single windows" part of `AppPower`. Each window (`Part`) has its own rules, idle time and level, from the same `PowerPolicy` as an app.

- The browser's own processes, and every page nobody named, get the lightest level any window needs.
- A process gets the lightest level of all pages it shows. Pages in one browsing context group (a sign-in window and the site that opened it) run together, and the site counts as in use while the other one is on screen (`BrowserPages.inUse`): it is waiting for an answer. A paused page with the same origin as a running one gets slices instead: it could hold a lock the other waits for.
- Which normal window is hidden Android can't say, as they look the same from outside: with all or none on screen it is clear, else the browser's word counts, unless it says of more windows that they are hidden than Android does. When a normal window comes up or is closed, all of them run for 10 s.
- **Close:** a website's window closes alone, also while others are used, by its own time in the background: neither a wake-up nor another window's closing starts it anew. Its question would bring it to the front over the window in use (Zen may raise its own), so for that time it stays behind (`AppPower.staysBehind`). After 30 s with a question it is paused again; with Force close the browser closes it without one (`skipNextCanClose`). A normal window is never closed alone, as its tabs would be gone: it stays paused until all windows are due, then the browser closes as before.
- Tabs behind the visible one in the same window go on.
- **Reload after a pause** ([launcher.md](launcher.md) "Websites as apps"): `AppPower.reloadReturned` sends `reload <window>` when a window is back on screen that was paused, alone or with the whole browser, or that was due to be (`PowerPolicy.wasDue`: the same rules, by the time it was hidden). Until 1.71.11 only a real pause counted. With the screen off the device usually sleeps before the 10 s are over, TAWC's timer with it: the page stood still for as long as you were away and didn't load again. The same when Android freezes TAWC (battery setting "Restricted"). Without a network it waits up to 30 s for one (not for a site on the device itself). The log has a line for each return ("back after N s, loads again" or "goes on").
- **The old page doesn't go on before that** (since 1.71.13): a plain reload waits in line behind everything that came in during the pause, and a busy page first worked through all of it (2.5 to 5.9 s and up to 2,500 messages in the lab, for a site with 200 messages a second; now 10 to 100 ms and none). So `evaluate` does `reloadReturned` first: the processes with pages of only that window (`BrowserPages.only`) stay held (`App.outgoing`) while the browser itself goes on, until it says `{"reloaded":<window>}`, at most 5 s. Without a network the old page is thus back after 5 s, and is replaced when there is one. What the browser does: [firefox.md](firefox.md).

**What keeps it safe:**

- A visible page can be given a process that stands still (a frame of the same site, the fifth tab of one). The browser says so before the page needs it (`window-global-created`): after 50 to 70 ms in the lab the process runs again.
- Calls start and end without an event. So TAWC asks for a fresh report (`look`) before it stops a page, which runs on without an answer, and before it pauses the whole browser, which waits 3 s for one. While a page in use keeps something awake it asks every 30 s. This also keeps a call alive in which nobody speaks and the microphone is off: before 1.69.5 it was paused after a minute.
- **Sound:** Firefox plays the sound of all pages in one thread that waits for each page with a running stream, audible or not. One stopped page like that silences the whole browser. `app_control::with_sound` recognises it (shared memory `cubeb-shm`, and its thread wakes up); such a page is only slowed down. A paused video has a stream that doesn't run, and may stop. Playing sound in the pages themselves (`media.cubeb.sandbox` off) would solve it too, but Firefox allows that only with `security.sandbox.content.level` 0 and then warns in every window, so not done.
- **What a server sends to a stopped page piles up**, as the browser goes on receiving it: large messages in shared memory, small ones in the browser's own (1 KB takes about 4). Only messages do that (WebSocket); a page's downloads and streams stop after about 5 MB. Until 1.72.9 stopped pages ran for 0.3 s once a minute, in which a busy page takes over what waits but reads none of it: with 5 MB/s it all stayed, 5 MB every second. Since 1.73.1 `AppPower` looks every 5 s at what the browser and its stopped pages hold: roughly (their own memory plus the device's shared memory), and closely (`app_control::held_memory`, all their open files, 20 ms) only when that has moved by 16 MB. Once it has grown by 32 MB the pages run until they have nothing left to do, at most 5 s, then again a second later if they got only part of it. Tablet: 5 MB/s stays below 95 MB, 20 MB/s below 110 MB at 9% of a core (27% unpaused), 1,000 messages a second of 1 KB within 30 MB. The 0.3 s once a minute stay, for all others.
- **A browser paused as a whole piles up nothing**: it doesn't read, the kernel's buffers fill (3 MB in the lab), and the server has to wait. The same goes for any other paused program.
- A browser that quits waits for every page (over 40 s with a stopped one): at `quit-application-granted` everything runs again.
- Media keys and notification taps wake the browser's pages (`AppPower.wake`).

`app_control.rs` keeps the pages stopped on their own (`hold`) apart from paused apps: pausing and continuing the browser leaves them as they are.

Tried and dropped: Firefox's own suspending of pages (`dom.suspend_inactive.enabled`) stops only timers, a page with a worker or a socket used as much as before.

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
- On an external display (DeX, a monitor) the resolution is always 100%.
- A running X11 app has its picture scaled after a change: right size, but its own drawing changes only when it is started again.
- Xwayland has one scale for all its windows, and most X11 programs read it once, when they start. It is therefore set from the app being launched, and stays while X11 windows are open. Another X11 app beside them has the right size but is drawn at the first one's resolution. One started from a terminal gets the app-wide GUI scale of the main screen.

### Which GUI scale

There is one for the main screen, one for it with keyboard and mouse (below) and one for every other display together (`Screen.external`), each with its own slider in Settings, in a distro's and in an app's Battery and display. For each kind of display on its own the first choice counts: the app's, its distro's, the one in Settings, then automatic. A choice is a number or automatic (`GuiScale.AUTOMATIC`, saved as `"auto"`; in the app-wide settings the key is just missing), so an app can be automatic below a distro with a fixed scale. `GuiScaleSlider` shows it: a checkbox for Automatic and, for a distro or app, one for the level above, each with the scale it stands for.

**Automatic** (since 1.61.0, `GuiScale.automatic`): Android's density / 160 in steps of 0.25, which makes things as large as in Android's own apps and follows Android's display size setting. It is held back so that the display's short side keeps 540 logical pixels (Zen needs 450), and an external display never goes below 1. Until 1.60.6 the default was a fixed 2.0: far too large on a monitor, and on a tablet too.

| Display | Density | Automatic |
|---|---|---|
| S23, 1080x2316 | 360 (set; 450 from the factory) | 2.0 (held back) |
| Tablet, 1536x2560 | 272 (set; 320 from the factory) | 1.75 |
| Monitor, 24" 1920x1080 | 125 | 1.0 |
| Monitor, 27" 3840x2160 | 223 | 1.5 |

The monitors' densities are what Android 16 computes from the size they report; Samsung's DeX may use a fixed 160. On the S23 in DeX the size on the monitor is right (the user, 2026-12-27); which density DeX gives was not read.

**With keyboard and mouse** (since 1.78.0, `deskGuiScale`): a third scale for the main screen, used while a keyboard and a mouse or touchpad are connected, both, as things can be smaller for a mouse than for a finger. The same levels and the same slider, but Automatic is one step (0.25) below the window's usual one on the main screen (`GuiScale.stepBelow`): 1.5 for 1.75, and 2.25 for an app with 2.5 of its own. That is the default since 1.80.0, also for existing installs without a choice; before it was off. Off (`GuiScale.OFF`, saved as `"off"`, -1 in the app-wide settings) keeps the usual one, and is a choice of its own at every level. A number counts by itself like the other two: with one chosen in Settings, an app with its own usual scale takes the one from Settings too, unless it has a choice of its own here. External displays keep theirs. Terminals have no GUI scale, so nothing changes there.

- `KeyboardAndMouse` watches Android's input devices, from the first time a window or a saved choice asks. The keyboard has to be one with letters, and not a cover folded back (`hardKeyboardHidden`).
- Many keyboards say they have a mouse and have none. So a mouse in the same device as a keyboard, or in one of the same vendor and product, counts only once its pointer has moved in a program's window (`realMice`, `moved`; remembered by the device's descriptor in `Settings.provenMice`), and so does one that isn't external. A touchpad that reports its fingers (`SOURCE_TOUCHPAD`) counts at once. In 1.78.0 the claim was enough: a Microsoft Designer keyboard alone changed the scale on the tablet, which has no mouse of its own in its device list (seen on 2026-12-25).
- The other way around isn't checked: a wireless mouse whose receiver reports a keyboard as well is enough alone, from its first movement on.
- A mouse held by a program (pointer lock, games) is reported as `SOURCE_MOUSE_RELATIVE`, a touchpad maybe without its mouse side: both still count.
- Connecting counts at once, disconnecting after 1.5 s, so a short dropout doesn't resize every program twice.
- The result is in `Screen.desk`: open windows follow it like a change of display, and `Settings.outputScale` for those without a choice of their own is sent again.
- On the tablet (the user, 2026-12-30, 1.78.0): with both connected open windows change, without the keyboard they change back, and a Bluetooth mouse alone changes nothing. With 1.78.1 the keyboard alone changes nothing either (the user, same day). Unit tests: `DisplaySettingsTest`, `GuiScaleTest`.

- `Screens` reads the density of the display itself, not of the window: One UI gives small windows another one (321 instead of 360 on the S23).
- `WindowScale` keeps the choices; `CompositorActivity` works out the scale for the display it is on, and again when that changes. The compositor gets a finished number, or 0 for the app-wide one of the main screen, which it knows (`nativeSetOutputScale`). That one is sent again whenever a window or a launch starts, as it may have changed with Android's display size.
- An app-wide scale saved before 1.61.0 stays, but 2.0 becomes automatic (`Settings.chosenBefore`). Those of distros and apps stay and count for the main screen.
- In test mode the app-wide scale is a fixed 2.0.

### Fullscreen with keyboard and mouse

Since 1.80.0 (`DeskFullscreen`, `DisplaySettings.deskFullscreen`, app-wide `Settings.deskFullscreen`): while a keyboard and a mouse or touchpad are connected, as above, windows use all of the main screen. The first choice counts: the app's, for a website its browser's, the distro's, the one in Settings. Unlike the scales it is synced, as a tile's Start fullscreen is.

- **Off:** they change nothing.
- **Hide Android bars:** the status and navigation bars are hidden for the window; a swipe from the edge shows them for a moment.
- **Like F11** (the default): the program is put into its own fullscreen mode as well (`nativeSetFullscreen`, the xdg Fullscreen state, as with a tile's "Like F11"). F11 or Back leaves that mode, but Android's bars stay hidden. It comes back when a keyboard and mouse connect again, not before. X11 programs aren't told, for them it is the same as hiding the bars.

Only windows that fill the main screen: in a split screen or pop-up window Android shows its bars anyway, and a program without its toolbars in half a screen is of no use. External displays keep their taskbar. A tile's Start fullscreen counts as well: a window it put into fullscreen stays there when the keyboard or mouse goes. So does one the program put there itself (a film).

- `CompositorActivity.followDesk` asks after every change of the input devices, the display, the split screen and the choices. What it made of a window (`DeskFullscreen.Window`) is kept by activityId, since Android recreates the Activity when a keyboard comes or goes.
- The wish is sent before the Surface is registered, so a new window's first configure already has it. For a window whose program isn't known yet, the choices of the program's last window are used, else the app-wide one; a program with a choice of its own may change once at the start.
- Terminal windows only hide the bars (`TerminalActivity.barsChanged`). TAWC's own screens keep them.
- Off in test mode. Unit tests: `DeskFullscreenTest`, `DisplaySettingsTest`. Confirmed in use by the user (2026-12-31).

### Checks

Checked on the Lenovo tablet on 2026-12-27 (1.61.0): a saved 1.75 stayed after the update; sliders and checkboxes at all three levels, each change seen by an open GTK 4 window; Android's display size from 272 to 320 and back changed Settings, a Wayland window (1.75, 2.0, 1.75) and Xwayland's dpi (168, 192) at once.

## Blur in recent apps

`DisplaySettings.blurRecents`, `RecentsBlur.kt`. Android has no option for it: it takes its picture of whatever the window shows when it goes, and until then the recent apps show the window itself. (`setRecentsScreenshotEnabled(false)`, Android 13, gives an empty card.) So the window covers itself with a blurred copy as soon as it is left, and takes the cover away when it is back.

- **When:** first comes the broadcast `ACTION_CLOSE_SYSTEM_DIALOGS` ("homekey", "recentapps"), which both halves of a split screen get, then `onTopResumedActivityChanged(false)`, also for another app coming up; `onPause` can be a second later, too late for what recents show meanwhile. Pulling down the notifications takes only the focus, so nothing blurs. In split screen losing the top is no reason, a tap on the other half does that.
- **The race:** with the home key Android captures the window about 34 ms after `onTopResumedActivityChanged` and 47 ms after the broadcast (Lenovo tablet, Android 14, atrace). 1.60.0 did without the broadcast there and lost by 10 ms every time. The home gesture and recents leave more time. So since 1.60.1 `setRecentsScreenshotEnabled` is off until the cover's frame is out (Android 13 and newer): a lost race gives an empty card, never the content. On Android 10 to 12 there is no such net.
- **The copy:** `PixelCopy` at a quarter of the size, from the SurfaceView or, for TAWC's own screen and the launch splash, from the Activity's window. Halved until a pixel is wider than 16 dp, then doubled again. The main thread waits for it, at most 100 ms; without a copy the cover is plain grey, never the content.
- **Also counts for** windows of programs TAWC has no entry for (the distro's choice), for its terminal windows, and for TAWC's own screen while the distro is open. A screen of TAWC opened above it (Settings) is what the card shows then, so nothing is covered. A locked distro keeps no picture of TAWC's own screen and its terminals at all ([distro-lock.md](distro-lock.md)).
- **Side effects:** a window also blurs behind another app's dialog, like Android's permission question. A shared window stays sharp for the others in the call: the compositor draws that picture itself.
- The card's title gives nothing away either: since 1.64.0 it is the program's name, not the window's title.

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

Single windows (tablet, 2026-12-28, 1.69.0 to 1.69.5, two websites that keep a core busy hidden behind another window of the same browser):

| | CPU, share of one core |
|---|---|
| Zen, as before (1.68.8) | 140% |
| Zen, both paused | 3% |
| Zen, one throttled (a chat with a message every 0.5 s), one paused | 12%, messages arrive in slices |
| Nothing of Zen visible, one throttled, the rest paused | 14% |
| Firefox, one hidden website, not paused | 86% |
| Firefox, paused | 2% |

A tap on a paused website shows it running after 0.1 s. While a page with a silent running stream was slowed, another page's sound lost nothing; stopped by hand it silenced it.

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

- **60 Hz when that is enough** ([rendering.md](rendering.md) "Refresh rate"), S23 Ultra on battery, brightness 30 of 255, Wi-Fi on, blocks of 2 minutes in turns, 2026-12-25: a small spinner in Zen 262 mA against 304 at 120 Hz (12 readings each: 43 less, +- 9, 14%), a nearly still page 247 against 270 (6 each: 23 less, +- 19, the same in both halves). 24 Hz on the still page saved another 6, inside the noise. The tablet doesn't follow requests, so nothing changes there.
- **Films and videos at their own rate**, same phone, battery and brightness, fullscreen in landscape in Zen, display capped with `peak_refresh_rate`, blocks of 76 to 108 s in turns, 2026-12-26: a 24 fps film takes 372 mA at 120 Hz (+- 4, 7 readings), 310 at 48 (+- 2, 6) and 292 at 24 (+- 2, 7): 80 less, 22%. A 30 fps video takes 358 at 60 Hz and about 329 at 30 (two blocks, a third one disturbed): about 8%. A nearly still page takes 208 at 60 Hz, 215 at 30 and 200 at 10: whatever still pages save is inside the noise. Since 1.57.17 they get 10 Hz all the same, as every bit counts on battery (user, 2026-12-26). TAWC's own app list went from 120 Hz all the time to 10 when still, which saves nothing measurable either: 180 mA at 120 (+- 1, 10 readings) against 186 at 10 (+- 5, 9; 181 without one outlier), S23 unplugged, brightness 30, 8 blocks of 110 s in turns, 2026-12-26. What saves is drawing less, and films.
- **What a higher minimum buys** in TAWC's own terminal, first letter after a pause: about 200 ms from 10 Hz, 90 from 30, 50 from 60 (3 each, key events). Linux windows don't need it (`Pace.hurry`).
- Measuring current on the S23: the gauge gives a new value every 30 s. `cmd battery get -f current_average` (its average since the last) scatters by about 30 mA, `current_now` (one moment) by 80; the charge counter moves in steps of 4.65 mAh. Leave out the first value after a switch. `settings put system peak_refresh_rate` caps the display from outside; `min_refresh_rate` does nothing there.
- S23 (One UI 9, Android 17, 1.71.10, 2026-12-28, `Test`): two website tiles in Zen, the hidden one's page stood still after about 10 s while the other ran on, and woke at once on a tap; swiping one away in recent apps left the other, the last one ended Zen in about a second. The blur in recent apps works there too.
- S23 (One UI 8.5, 2026-12-25, `Test`): "Throttled" on screen brings the display to 60 Hz, with half the pictures and cores 0 to 2; in the background Zen pauses 10 s after leaving (0 ms CPU, running again within 1 s), "Throttled" gives it its short turn every 3 s, "1 minute, Close" closes it at 60 s, and with sound it is neither paused nor closed. Resolution 75% and a GUI scale of its own arrive in the programs.
- **"Restricted" in Android's battery settings for TAWC** (`cmd appops get <pkg> RUN_ANY_IN_BACKGROUND` = `ignore`): Android takes TAWC's foreground services down as soon as another app is in front. A whole-screen share ends then, and programs with sound go on in the `/background` cpuset (the three slowest cores on the S23) after 2 s instead of `/foreground`. A call in the background loses its microphone (exact silence) and camera (black at 10 fps) after about 3 s. TAWC needs "Unrestricted" or "Optimized" there. Until 1.60.4 the service also stayed down for good, even once the setting was changed: Android says nothing when it takes a service out of the foreground. Now `SessionService.followCapture` looks at the type the service still carries whenever a TAWC screen comes up, and raises it again.
- Pausing saves about 0.06 W either way: within the noise with the screen on, about a quarter of the use with it off. Closing saves nothing measurable on top.
- In front, both settings save only while something moves: throttled 16%, 50% resolution 9%. The test page moved a fixed step per frame, so throttled it also scrolled at half the speed.
- Screen-off segments include up to a few seconds of lit screen, the same for all states.
- Method: `current_now` every second (works only unplugged), equal interleaved segments, no adb traffic meanwhile. Under about 0.05 W nothing can be shown this way.
