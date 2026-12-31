# TAWC

Run desktop Linux programs on Android, without root, on the phone's own GPU drivers.

This is a fork of [wmww/tawc](https://github.com/wmww/tawc) (Tess's Android Wayland Compositor), with many additions for daily use on phones and tablets. It follows upstream and merges its changes.

## What it does

- Installs a normal Linux distro inside the app: Debian sid, Arch Linux ARM or Ubuntu 24.04 LTS.
- Runs terminal and graphical programs (Wayland and X11), hardware accelerated through Android's graphics drivers.
- Gives every Linux program its own Android window: in recent apps with its own icon (Samsung shows TAWC's there), in split screen, on a monitor (Samsung DeX), and on the home screen if you want. Closing a window in recent apps really closes it, without a question, so save your work first.
- Uses the Android keyboard, a mouse, a hardware keyboard and touch.
- Includes terminals (Termux's terminal widget; the Termux app isn't needed), a list of everything that runs, Android folders inside Linux, and ssh access to the distro.

Under the hood: `tawcroot` runs the distro without root (like PRoot, but faster), a Smithay-based Wayland compositor shows the windows, and a libhybris fork lets glibc programs load Android's GPU drivers. Internals are in [notes/](notes/README.md).

## Finding your way

TAWC has four places, in a bar at the bottom or, on a wide screen, at the left:

- **Apps:** the apps of one distro, which you pick at the top. Open windows come first, then websites, programs, terminals and SSH connections. "+" adds more. A right click or long press on an app opens its menu, with its settings.
- **Running:** everything that is open, by distro, also installs and updates with their progress. Exit closes a distro.
- **Distros:** a page for each distro with all that belongs only to it: apps from the catalog, updates, Android folders, networks, sync, SSH access, lock.
- **Settings:** what counts for all of TAWC or for the device.

How apps run (size, touch, battery and so on) can be set for everything, for a distro or for a single app, on pages that look the same everywhere. Each setting says whose value it uses. The search on Apps finds settings too, not only apps.

## What this fork adds

- **App catalog:** one-tap install and uninstall of Firefox, Chromium, Zen Browser, LibreOffice, Files, VLC, Audacity, Easy Effects, KeePassXC, Remmina, Sublime Text and more, set up to work out of the box.
- **Websites as apps:** add a website and it gets a tile with its own icon and a window of its own that shows only the website (the address bar is optional). It can have a second address that is used while the distro is on a VPN; in Firefox and Zen an open window switches by itself and keeps the page. With Firefox and Zen, a website can load again as soon as you come back to it after a pause (off by default). Its menu can also open it as a normal browser tab.
- **SSH connections:** a tile that opens a terminal on another machine. It can connect differently while the distro is on a VPN, go through an entry machine first, and run a command once it is there, such as `screen -dr`. TAWC types the passwords you save with it, so `sshpass` isn't needed, and keeps them encrypted.
- **Split screen:** two Linux programs side by side. Android's own split screen menu only pairs different apps, so TAWC does it: right-click or long-press an app and choose "Open in split screen", then tap the next one. Programs that are already open move over, and what a program opens stays in its half. Starting it from the full screen needs Android 12L or newer.
- **Terminals in windows of their own:** each terminal and SSH connection has its own card in recent apps and its own battery and display settings. The row of extra keys and Android's bars can be hidden, and a window can stay open when its program ends.
- **Android Debloater:** lists the device's Android apps with how safe they are to remove, and disables or uninstalls them, one or several at once, without root and without a computer. Preinstalled apps can be restored later, without their data. It uses Android's own Wireless debugging: you pair TAWC with it once, and from then on TAWC switches it on when it's needed and off again. It is in Settings, and needs "Android Debloater" from the catalog in one of your distros. The ratings come from [Universal Android Debloater Next Generation](https://github.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation) and are downloaded when you open it.
- **Sync between devices:** per distro, off by default. Keeps websites, SSH connections, apps and their settings, packages, repositories, ZeroTier networks, battery settings and the lock password the same on every device, through a folder that Syncthing (or something else) carries between them. Everything in that folder is encrypted with a passphrase you type once on each device. New apps install by themselves or after asking, and mobile data is only used if you allow it.
- **Sound and camera:** Linux programs play and record sound through Android, and the phone's cameras show up as webcams. Android asks for the microphone and camera when a program first uses them, and a call keeps both while you use another app. Easy Effects can clean up the microphone (noise reduction, compressor, equalizer).
- **Notifications:** Linux notifications appear as Android notifications; tapping one opens the right window.
- **Media:** what a Linux program plays shows up in Android's media player, with cover and buttons, and the screen stays on while a video plays. Videos run evenly, in any program: each picture is shown for as long as it should be. That works best in full screen.
- **Screen sharing:** share a Linux window or the Android screen from Firefox or Chromium.
- **ZeroTier:** built-in ZeroTier networks, per distro. A network can carry all of a distro's traffic through an exit node; without the tunnel that distro then has no internet, instead of going around it. Each network can stay off on Wi-Fi networks you name (checked while TAWC is open; needs precise location allowed and Android's Location on). If TAWC can't see the Wi-Fi's name, it asks before connecting. Built to stay connected when the phone moves between Wi-Fi and mobile data.
- **Locks:** a distro can ask for your fingerprint or screen lock before it opens or one of its apps starts. So can a single program, website, SSH connection or the Terminal, if you want also each time you come back to it. On a device without a screen lock, TAWC asks for a password you choose.
- **KeePassXC:** its databases open with your fingerprint, or with TAWC's lock password on a device without one. You save a database's password once, in KeePassXC's app settings; it is encrypted and stays on the device. KeePassXC's global Auto-Type works too: a key combination of your choice opens its search from any window of the same distro and types the login you pick into that window. That needs KeePassXC 2.8 or newer, which Debian sid and Arch have and Ubuntu 24.04 doesn't. Other programs that ask through the desktop portal can get such shortcuts as well.
- **Blur in recent apps:** off by default. The cards in Android's recent apps show a blurred window instead of what is in it. If Android is faster than the blur, the card stays empty (Android 13 or newer; before that it can occasionally stay readable).
- **Syncthing:** install it from the catalog and its tile starts it and opens its page in a window of its own, already logged in. It keeps syncing in the background with its own notification until you stop it or close its window. By default that window closes after an hour in the background, like any other; to sync for longer, change that in its app settings under "Background and battery". Its name, icon and browser are there too.
- **Keyboard everywhere:** the on-screen keyboard also works in X11, Qt, Chromium and Electron programs, plus a floating keyboard button for programs that never ask for it. It can also open at start when a program starts with a text field selected.
- **Pen and touch:** a stylus works as a mouse (hover, tooltips, side button for right click); finger taps and double taps work reliably in GTK; drag and drop with a mouse or a finger; gamepads and pointer lock.
- **Graphics:** a choice of driver (libhybris, Vulkan, Zink, CPU); Chromium-based programs run on the GPU through Vulkan; WebGL in Firefox and Zen stays on the GPU; programs and TAWC redraw only what changed; smoother frame pacing; in split screen, the window without focus keeps drawing.
- **Files and defaults:** image thumbnails, storage folders in Files and file dialogs, a default program per file type, `xdg-open`, and a Linux browser for Android's links.
- **Themes:** light, dark and black, or as Android has it. Linux programs follow, with Android's accent color.
- **Android's home screen:** programs and websites can go there, with a background color of your choice behind the icon (black by default).
- **Battery:** Linux programs you don't see are paused after 10 seconds and closed after an hour, but not during calls, sound, screen sharing, downloads or installs. Terminals and SSH connections are only slowed down: connections stay up, and work goes on at about a tenth of the speed. A terminal in which nothing changes lets the screen turn off. Each distro, program, website and terminal can choose otherwise: keep running, slow down (also on screen), pause or close. In Firefox and Zen this works per window: a website in the background is paused, slowed down or closed by its own settings while you use another window of the same browser. What a paused website still receives doesn't pile up in memory: it runs for a moment now and then to work through it.
- **App size** (GUI scale): automatic (about as large as in Android's own apps), or your own value for everything, a distro or a program. While a keyboard and a mouse are both connected, everything is one step smaller, unless you choose another scale for that or turn it off. A monitor has a scale of its own, and a program that is open on the phone moves to the monitor when you open it there.
- **Fullscreen with keyboard and mouse:** while both are connected, programs use the whole screen, without Android's bars and in their own fullscreen mode, as with F11. You can choose to only hide the bars, or turn it off, for everything, a distro or a program. Not in split screen or on a monitor.
- **Resolution and refresh rate:** a lower resolution saves power while things move. On displays that can, the refresh rate is at its highest only while you touch or type. Otherwise it is at most half of that (60 of 120 Hz, but also 60 of 90), and less for still pages, terminals and films, no lower than the minimum you choose (24 Hz unless you change it). If the display stays at its highest rate anyway, videos make use of it.
- **Several distros at once:** each has a color of its own, and while it runs its own notification, with Exit and Keep awake. Exit closes everything in that distro and leaves the others running. Sound works in one running distro at a time.
- **Android folders:** a distro sees the Android folders you choose. TAWC changes these binds only while nothing runs in the distro and offers to close what does. It also tells you when a bind hides files that are already in the distro's own folder, since they still take up space.
- **Distros:** Ubuntu 24.04 LTS is supported, and package mirrors can be picked by region. Installs and updates go on when you leave TAWC or swipe it away. Distros follow Android's time zone.

## Install

Download the APK from [Releases](https://github.com/blchinezu/tawc/releases). It needs Android 10 or newer on an arm64 device. Tested on a Galaxy S23 Ultra (Android 17) and a Lenovo tablet (Android 14).

**Recommended keyboard:** [Unexpected Keyboard](https://f-droid.org/packages/juloo.keyboard2/), free and open source, on F-Droid. It has the keys Linux programs need and most Android keyboards lack, such as Ctrl, Alt, Esc, Tab and the arrows. Any other Android keyboard works too.

TAWC's APK is signed with a different key than upstream's builds, so it can't update them: uninstall those first (this deletes their distros).

## Build

The host only needs Docker:

```sh
scripts/docker/build-apk.sh                  # debug build, app ID me.phie.tawc.dev
scripts/docker/new-release-key.sh            # once, before the first release build
scripts/docker/build-apk.sh --release --version 1.2.3 --name my-build
```

Details in [notes/building.md](notes/building.md).

## Limitations

- No sandbox beyond Android's own: a Linux program can escape tawcroot.
- The phone's drivers offer OpenGL ES and Vulkan; desktop OpenGL only through Zink, which is unstable. Games are mostly untested.
- Fast, but not native speed.
- Some devices, among them the two above, don't let apps tie connections to a VPN. All of a distro's traffic still goes through the ZeroTier tunnel there, with one gap: while another VPN app takes over, a connection to a device in the phone's own Wi-Fi, or to anywhere on some mobile networks, can go around it for a moment.
- Android 12 and newer may kill processes past about 32 (the phantom process killer). On Android 14 and newer, turn on Developer options > "Disable child process restrictions".

## License

TAWC's own code is MIT ([LICENSE.MIT](LICENSE.MIT)), except `imtawc/`, which is LGPL-2.1-or-later (it's based on GTK's input method module). The release APK includes termux-shared's extra-keys widget, which is GPLv3-only, so the app as a whole is GPLv3 ([LICENSE](LICENSE)). Bundled third-party code keeps its own GPLv3-compatible license (for example the ZeroTier core, MPL-2.0). The full list is in the app under Settings > About > Licenses.
