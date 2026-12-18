# Firefox on Debian: the camera shows in your own preview, but others in a Teams call see nothing

Reported 2026-12-16 from a Teams call in Firefox on the S23 (TAWC 1.19.9): sound works both ways, the self-view shows the camera, everyone else sees a blank or grey picture.

## Cause

Not the camera emulation. Firefox agrees to send H.264 and then has no H.264 encoder, so it sends no video and reports no error. Three things combine:

- Debian's `/etc/firefox/firefox.js` turns off the OpenH264 plugin (`media.gmp-gmpopenh264.enabled` false), the only H.264 encoder Firefox uses for calls on Linux without VA-API.
- On any accelerated GPU Firefox counts "hardware H.264 for WebRTC" as available (`DefaultCodecPreferences::HardwareH264EnabledStatic`; the blocklist check has no probe behind it on Linux), so H.264 stays in the list it offers to the site. With software GL (a container) it is not offered at all.
- The fallback in `WebrtcVideoCodecFactory.cpp` finds no platform encoder. Installing `libavcodec63` (which TAWC skips, because `APT::Install-Recommends` is 0) does not change that.

That Teams picks H.264 is inferred from other people's reports, not seen in a Teams call.

## Measured

Tablet, TAWC 1.21.2, Firefox 162.0-1, a call from one page to itself, TAWC's front camera at 1280x720, 12 s:

| Plugin | Codec | Frames sent | Other side |
|---|---|---|---|
| off (Debian default) | H.264 | 0 | no picture, self-view fine |
| off | VP8 | 251 | picture |
| on | H.264 | 234 | picture, same brightness as the self-view |
| on | VP8 | 246 | picture |

With `libavcodec63` installed and the plugin off: H.264 still 0 frames (Firefox's test picture). Scripts: `tmp/webrtc/` (`repro/`, `dev.py`, `dev3.py`, `dev4.py`).

## Fix (2026-12-16, build 1.21.3 firefox-h264)

TAWC turns the plugin back on by itself, in every distro whose Firefox package turned it off, also for a Firefox installed by hand: `FirefoxDefaults.kt`, notes/firefox.md "OpenH264". Checked on the tablet with 1.21.3: a new profile installed the plugin 23 s after start, nothing set by hand; H.264 loop 229 sent, 228 received. Open: a real Teams call on the S23 with 1.21.3 or newer. Delete this file once the user confirms it.

On an older build: `about:config`, set `media.gmp-gmpopenh264.enabled` to true, wait about 20 s for the download, reload the Teams page.
