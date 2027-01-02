# Location for Linux programs

Since 2.5.0 a website can learn where the phone is, as in an Android browser: TAWC offers the XDG desktop portal's Location interface (version 1) on each distro's session bus, and Android's position goes out through it. `notify/LocationPortal.kt` is the bus side, `location/PhoneLocation.kt` the Android side. The user's decisions: only while TAWC is on the screen, one question per program, and only browsers for now (no GeoClue, no gpsd).

## Who may know, and when

- **Three questions, each once:** TAWC's for the program (`Questions.Location`, `ProgramKeysActivity`), Android's for TAWC (precise or approximate, both will do), the browser's for each website. TAWC's answer is kept in `shortcuts.json` ([shortcuts.md](shortcuts.md)) by the program's name (`location`; absent = not asked), a no as well; closing the question without an answer asks again the next time. The program's page has a switch for it once it asked; switching it off ends running sessions at once.
- **Only while a window of the program's process is on the screen** (`PhoneLocation.onScreen`). Otherwise Android isn't asked for anything, so no GPS runs for a program in the background. If none of its windows is known, any window of its distro counts.
- **How often:** every second when the program wants it exactly, every 10 s otherwise. Android 12 and newer: the `fused` provider; older: network, and GPS when exact (`choose`), where a rough position doesn't replace an exact one for 10 s (`counts`). A position Android knows from the last 30 s is sent at once.
- **Location off in Android**, or not permitted there: a toast says so, and the program gets "no position".
- Any program on the bus that uses this portal is asked about, not only browsers.

## Firefox and Zen

- `widget.use-xdg-desktop-portal.location` = 1 in `tawc-browser.js` ([firefox.md](firefox.md)). The default (2) uses the portal only in Flatpak or with `GTK_USE_PORTAL`, which would change the file dialogs too.
- They ignore a refusal: after 12 s without a position they ask Google's service, which guesses from the internet address. That was the only way before. So a first time in which the questions take longer than 12 s can end with the rough position; the next try is right.
- The calls block their main thread, so the portal answers `CreateSession` and `Start` at once and the question runs behind them. All sessions have the same name; a new one replaces the old.

## Chromium

- **From version 162 on.** The portal code is there since 156 or earlier, but crashes the browser at the first request (calls on the wrong thread; fixed on 2026-12-21, crrev.com/c/8780936, not in 159 stable, 161 beta or 162.0.8222). So the start command asks `--version` and adds the feature only from 162 on (`EntryLauncher.locationFeature`), and only for the browser itself, not for Electron programs. Older ones work as before.
- The feature is off on Linux: `--enable-features=LocationProviderManager:LocationProviderManagerMode/PlatformOnly`. `HybridPlatform2` would stay on Google's service after one refusal.
- **Only the last `--enable-features` counts**, so there is one, put together from the user's own (in the command, `~/.config/<name>-flags.conf` or `/etc/chromium.d`), those of the Vulkan route ([gpu-programs.md](gpu-programs.md)) and this one.
- It asks roughly first and again when a site wants it exactly.
- Google Chrome's process is called `chrome`, its command `google-chrome-stable`: its page doesn't find the answer, so no switch there.

## Tests

`LocationPortalTest`, `PhoneLocationTest`, `EntryLauncherTest.chromiumLocation`. With real browsers on the PC (2027-01-02): the real portal code with a made-up position on a `dbus-daemon`, and a page calls `getCurrentPosition` and `watchPosition`. Firefox 162, Zen 1.28b and Chromium 162.0.8255 got the position and followed it; refused, Chromium told the page so and the other two fell back after 12 s; Debian's Chromium 156 crashed with the feature and didn't without it. On a device (the user, 2.5.0, 2027-01-02): Zen with Google Maps.
