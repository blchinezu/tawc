<h1 align="center"><img src="app/icon.svg" width="60" height="60" align="center" alt=""> TAWC</h1>

<p align="center">
  <b>Desktop Linux programs on your Android phone or tablet.</b><br>
  No root. On the device's own GPU. Each one in a window of its own.
</p>

<p align="center">
  <a href="https://github.com/blchinezu/tawc/releases/latest"><img src="https://img.shields.io/github/v/release/blchinezu/tawc?label=download&color=E24614" alt="Download the latest release"></a>
  <img src="https://img.shields.io/badge/Android-10%20or%20newer-2D6CDF" alt="Android 10 or newer">
  <a href="LICENSE"><img src="https://img.shields.io/badge/license-GPLv3-3A3A42" alt="License: GPLv3"></a>
</p>

<p align="center">
  <img src="docs/images/tawc.webp" width="900" alt="TAWC on a tablet and a phone">
</p>

TAWC installs a real Linux distro inside an Android app: Debian, Arch or Ubuntu. Its programs open next to your Android apps, with sound, camera, location, notifications and your keyboard. It is a fork of [wmww/tawc](https://github.com/wmww/tawc), Tess's Android Wayland Compositor, made for daily use.

## Features

<table>
  <tr>
    <td width="33%" valign="top"><b>Real windows</b><br>Linux programs show up in recent apps, in split screen, on a monitor and on your home screen.</td>
    <td width="33%" valign="top"><b>App catalog</b><br>Firefox, Zen, LibreOffice, VLC and many more with one tap. Everything else with apt or pacman.</td>
    <td width="33%" valign="top"><b>GPU accelerated</b><br>Wayland and X11 programs draw with Android's own graphics drivers.</td>
  </tr>
  <tr>
    <td valign="top"><b>Websites as apps</b><br>Any website gets its own icon and window, without an address bar.</td>
    <td valign="top"><b>Terminal and SSH</b><br>One tap opens a shell, here or on another machine, and its folders show up in your file manager.</td>
    <td valign="top"><b>Keyboard, mouse, touch, pen</b><br>With a keyboard and mouse, programs get smaller and use the whole screen.</td>
  </tr>
  <tr>
    <td valign="top"><b>Easy on the battery</b><br>Programs you don't see are paused, and the display slows down when nothing moves.</td>
    <td valign="top"><b>Several distros</b><br>Side by side, each with its own apps, settings, color and fingerprint lock.</td>
    <td valign="top"><b>Private networks</b><br>ZeroTier is built in, per distro. It can carry all of a distro's traffic.</td>
  </tr>
  <tr>
    <td valign="top"><b>Sync</b><br>The same apps and settings on all your devices, encrypted, through a folder you share.</td>
    <td valign="top"><b>KeePassXC</b><br>Opens with your fingerprint and types logins into other programs.</td>
    <td valign="top"><b>Android apps</b><br>Install APKs and remove preinstalled apps over adb, without a computer.</td>
  </tr>
</table>

## Screenshots

<table>
  <tr>
    <td width="25%" align="center" valign="top"><img src="docs/images/apps.webp" alt="Apps"><br><sub><b>Apps</b><br>Grouped as you like</sub></td>
    <td width="25%" align="center" valign="top"><img src="docs/images/distro.webp" alt="A distro's page"><br><sub><b>Distros</b><br>One page for each</sub></td>
    <td width="25%" align="center" valign="top"><img src="docs/images/firefox-3d.webp" alt="Firefox with a 3D page"><br><sub><b>Firefox</b><br>3D on the phone's GPU</sub></td>
    <td width="25%" align="center" valign="top"><img src="docs/images/settings.webp" alt="Settings"><br><sub><b>Settings</b><br>Light, dark and black</sub></td>
  </tr>
  <tr>
    <td align="center" valign="top"><img src="docs/images/catalog.webp" alt="The app catalog"><br><sub><b>Catalog</b><br>Tick what you want</sub></td>
    <td align="center" valign="top"><img src="docs/images/website.webp" alt="A website as an app"><br><sub><b>Websites</b><br>As apps of their own</sub></td>
    <td align="center" valign="top"><img src="docs/images/qbittorrent.webp" alt="qBittorrent"><br><sub><b>qBittorrent</b><br>A desktop program on a phone</sub></td>
    <td align="center" valign="top"><img src="docs/images/app-size.webp" alt="Choosing the size of apps"><br><sub><b>App size</b><br>For everything or one app</sub></td>
  </tr>
</table>

## Get started

1. Download the APK from [Releases](https://github.com/blchinezu/tawc/releases/latest). It needs Android 10 or newer on an arm64 device.
2. Open TAWC, pick a distro, then tick the programs you want.
3. Get [Unexpected Keyboard](https://f-droid.org/packages/juloo.keyboard2/), free and open source. It has the keys Linux programs need, such as Ctrl, Alt, Esc and the arrows.

Coming from the original TAWC? Uninstall it first, since it is signed with a different key. This deletes its distros.

## Good to know

- **Many programs at once:** Android 12 and newer may close some of them. On Android 14 and newer, turn on "Disable child process restrictions" in Android's Developer options.
- **Swiping a window away closes it** without asking, so save first.
- **Games are mostly untested.** The drivers offer OpenGL ES and Vulkan; desktop OpenGL is experimental.
- **No extra sandbox:** Linux programs can do what the TAWC app may do.
- **ZeroTier for all traffic:** on some devices, a connection can go around it for a moment while another VPN app takes over.

## How it works

`tawcroot` runs the distro without root, like PRoot but faster. A Wayland compositor built on Smithay shows the windows, and a fork of libhybris lets Linux programs load Android's GPU drivers. More in the [notes](notes/README.md).

## Build

You only need Docker:

```sh
scripts/docker/build-apk.sh                  # debug build
scripts/docker/new-release-key.sh            # once, before the first release build
scripts/docker/build-apk.sh --release --version 1.2.3 --name my-build
```

Details are in [notes/building.md](notes/building.md).

## License

TAWC's own code is MIT ([LICENSE.MIT](LICENSE.MIT)), except `imtawc/`, which is LGPL-2.1-or-later (it's based on GTK's input method module). The release APK includes termux-shared's extra-keys widget, which is GPLv3-only, so the app as a whole is GPLv3 ([LICENSE](LICENSE)). Bundled third-party code keeps its own GPLv3-compatible license (for example the ZeroTier core, MPL-2.0). The full list is in the app under Settings > About > Licenses.
