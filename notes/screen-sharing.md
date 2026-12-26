# Screen sharing

A Linux app that shares a screen or window on Wayland (Teams, Meet or Zoom in Firefox or Chromium, OBS) asks the ScreenCast desktop portal and receives the picture as a PipeWire video stream. TAWC serves both ends: the app gets one of the open Linux windows or the Android screen, the user picks which, every time. Status 2026-12-17: works on the Lenovo tablet with Firefox 162 and Chromium 156 (windows since 1.23.4, the screen since 1.24.0); not tried in a real Teams meeting or on the S23 yet.

## Shape

```text
Firefox: getDisplayMedia, "Use operating system settings"
  -> D-Bus org.freedesktop.portal.ScreenCast  (notify/ScreenCastPortal.kt)
  -> window picker                            (share/ShareWindowActivity.kt)
  -> nativeStartShare(token, activityId)      (compositor/src/screenshare.rs)
  -> tawc-share in the distro                 (screenshare/tawc-share.c)
       <- share.sock -> compositor: buffers one way, "drawn" the other
       -> PipeWire node, linked by WirePlumber -> Firefox
```

- **Portal.** `ScreenCastPortal` shares the name, object and bus connection of `SettingsPortal` (notes/appearance.md). Version 4. Chromium asks twice for one share (a preview in its own dialog, then the share itself), so it gets a restore token that stands for the window just picked: good once, for the same bus client, until 10 s after the first share ends. Nothing else is shared without asking. Source types: the Android screen and windows; the picker offers what the app asks for (Chromium's "Entire Screen" and "Window" tabs ask for one each). Cursor modes: hidden only. Sessions and requests belong to the bus client that made them and end with it.
- **PipeWire connection.** `OpenPipeWireRemote` answers with a file descriptor. `tawc-share` opens that connection and the compositor passes it on (`nativeOpenShareRemote`): PipeWire's access module looks at `/proc/<pid>/root` of whoever connects, and takes TAWC's app process, which is no guest, for a sandboxed app that has to wait for permission.
- **Sending descriptors over D-Bus.** `LocalSocket.setFileDescriptorsForSend` keeps its list for later writes too, so `DBusConnection.write` clears it after each message. Without that the next message failed with `EBADF`, TAWC dropped the bus, and every GTK app in the distro quit with it. `SessionBus` now also reconnects once before it gives a bus up.
- **`tawc-share`** is a glibc program for the distros, linked against the distro's `libpipewire-0.3.so.0`, shipped as `assets/screenshare/<abi>/tawc-share` and copied to `share/screenshare/` (guest `/usr/share/tawc/screenshare/`). One process per share, a `GuestServices` entry. It owns the PipeWire stream and its buffers (memfds) and knows nothing about windows. Messages: `screenshare/protocol.h`. It prints `node N` once the stream exists; Kotlin reads that. The share is over when it exits, whoever started the end.
- **Audio setting.** PipeWire is the one the audio stack runs (notes/audio.md), so with "Sound for Linux apps" off, or in a second distro, there is none; the user gets a dialog that says so.

## Capture

A shared window is drawn a second time, into a hardware buffer, only when something was committed, at most 30 times a second. The size is the window's, shrunk to 1920x1200 pixels' worth (`share_frame.rs`). Dialogs, menus and popups of the window are in it; the buffer-type tint is not.

- The buffer has the `CPU_READ_OFTEN` usage, and the `tawc-share-copy` thread waits for the GPU fence, locks it and copies it into the stream's memory. The buffer is BGRA, the stream's byte order, so that is a plain copy. The format isn't in the NDK, so each new buffer is checked with one red pixel; where the driver refuses it or stores it another way the buffer is RGBA and the thread swaps red and blue (as it does for the Android screen, whose pictures are RGBA). Tablet (Mali-G77), measured with the swap on the CPU: 1 ms on the compositor thread and 8 ms on the copy thread per 2042x1128 frame, and a 120 fps page in Firefox stays at 120 fps. `glReadPixels` into a pixel buffer, the first version, took 39 ms per frame on the compositor thread: GL maps those uncached.
- While an app watches, the window counts as shown (`DesktopRegistry::host_shown`): not `Suspended`, frame callbacks go on (at the share's 30 fps when it isn't on screen), so it stays live behind other apps and after Home. `host_on_screen` is the old meaning. Other limits (calm windows, a frame rate limit) may let the window wait at the refresh where the share would send its callbacks: that turn stays open until they really go out (`share_frame.rs` `Turns`). Counted as sent, the two limits could miss each other for good, and the share stood still until the window was shown again (1.54.0 to 1.55.0, found 2026-12-25: 5 of 6 switches with a moving Chromium page).
- A new window size reaches the stream after 300 ms without another change (the on-screen keyboard resizes in steps); until then the picture is fitted into the old size with bars.
- PipeWire loses the first frame of a stream that has never called `pw_stream_trigger_process`, because `pw_stream_queue_buffer` then drives it the old way as well. `tawc-share` triggers once when the stream starts. A still window sends nothing else, so without this Firefox waited forever. The last picture is sent once more after 500 ms without a change, in case that one got lost.

## The Android screen

`ShareWindowActivity` asks Android for a MediaProjection (its dialog can't be skipped; some devices also offer a single app there: the S23 does, as the default, the Lenovo doesn't), `ShareScreenService` goes into the foreground with Android's answer, and `ScreenCapture` lets Android draw the screen, scaled to the stream's size, into an `ImageReader`. The newest picture goes to the compositor's copy thread and from there the same way as a window's (`nativeShareFrame` blocks until it is copied, so the picture can't be closed under the copy). Nothing is drawn by TAWC.

- **Microphone and camera.** Android silences the microphone and takes the camera away when TAWC leaves the screen, which is exactly what happens when the user shows another app in a call. So the service also has the `microphone` and `camera` types (since 1.48.0 the session service has them too, whenever something records: notes/session-service.md), as far as the Audio and Camera settings and the permissions allow Linux apps to use them. That only works because it starts while the picker is visible. Checked: at the home screen without a share the microphone is `silenced:true` and the camera black; with the screen shared both stay live in another app, and stop with the share.
- **Size.** `MediaProjection.Callback.onCapturedContentResize` from Android 14, a `DisplayListener` before that or where it isn't called. A picture of a new size makes the compositor ask for a stream of that size and is sent again until the stream has it.
- **One at a time.** A second capture makes Android end the first; its app is told. Android can also end one by itself (status bar chip, the lock screen on newer versions); the page sees its track end.
- **Chromium's second request** would need a second Android dialog, so a capture whose share handed out a restore token waits 3 s for it (`ScreenShare.stop(mayResume)`). Firefox asks for a token too but never uses it, so its captures end 3 s after the share.
- **Cost.** Android composes the whole screen a second time at every refresh. On the tablet a 120 fps page in Firefox drops to about 47 fps; with Android's own `screenrecord` at the same size it drops to 35, and a smaller size hardly helps. There is no public way to ask for fewer refreshes. Sharing a window doesn't have this cost.

## What the user sees

The picker lists the Android screen first, then the open windows, most recently used first. While sharing, a notification names the app and the window (or says "your screen") and has "Stop sharing"; it has its own group and a silent default-importance channel, so Android doesn't fold it into "TAWC running". Closing the window, stopping in the app, stopping in the notification and quitting the app all end the share and remove it. An app that asks while TAWC isn't on screen gets a refusal after 5 s, because Android blocks the picker.

## Not there

- The mouse pointer in a shared window. Android draws it, so it isn't part of the window.
- Sound.

## Testing

- `NotificationServerTest` ("Screen sharing") runs the portal against the fake bus; `ScreenSharesTest` the picker's naming; `rustc --edition 2021 --test compositor/src/share_frame.rs` the size and pixel math.
- `tawc-share` can be tried on a PC: any Debian sid container with `pipewire` and `wireplumber`, a socket that speaks `protocol.h`, and a consumer.
- Also share a window that keeps moving, put another one in front and watch the share for some seconds, several times: whether it goes on can depend on the refresh at which it was hidden.
- On a device: a page on `http://127.0.0.1` that calls `getDisplayMedia` from a click. Test with a still window too, not only with an animation. Ask while the page's window is on screen: Firefox shows its own prompt only there.
- Checked on the S23 (One UI 8.5, 2026-12-18): a Firefox window (about 30 fps, right pixels, a still window too) and one app (Settings, which Android brings to the front; frames follow its changes). Locking the phone ended the single-app share cleanly.
- Checked on the S23 with 1.55.1 (2026-12-25), counted in blocks of 16 by 16 pixels against a screenshot: Zen's own window, 0 of 8910 wrong, also after a change and after turning; a Chromium window shared by Zen goes on behind Zen and in front, 5 of 5 switches; the whole Android screen, 0 of 8832 wrong while TAWC is in front. The whole-screen share ends when TAWC is left if Android's battery setting for TAWC is "Restricted" ([battery.md](battery.md)).

### Checks (tablet, 1.55.1, 2026-12-25)

Zen and Chromium in Debian, the shared picture compared with a screenshot in 16 px blocks: no block differed in any case.

- Zen's own window: single boxes, list scrolling, menus, a whole page change, turned to portrait and back during the share (2042x1128 to 1204x1912), a WebRTC call (VP8 30/s, H.264 20/s).
- The whole Android screen (1960x1176), from Zen and from Chromium; Chromium's own window.
- A window behind the browser: a Chromium page that moves all the time (6 of 6 switches went on, 25 to 30 pictures a second), Files while 40 new files appeared.
- Closing the shared window and "Stop sharing" in the notification both end the share in the page (`ended`).
