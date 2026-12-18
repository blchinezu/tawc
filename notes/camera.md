# Camera

Linux apps see the phone's cameras as webcams at `/dev/video0` and up, served by tawcroot's V4L2 emulation (`tawcroot/src/v4l2_emu.c`) from the app's camera server (`app/src/main/java/me/phie/tawc/camera/`). Goal: video calls (Teams in Firefox). Others in a call see the camera only if Firefox can encode what the site asks for: notes/firefox.md, "OpenH264". Status, 2026-12-10: verified on the S23 in Firefox, first with a test pattern, then with the Camera2 sources; landscape came out upside down there (the phone's turn was added with the wrong sign), fixed in release 1.0.1 (`PhoneCamera.uprightTurn`, `UprightTurnTest`) and confirmed on the phone.

## Why V4L2

Firefox on Linux captures through V4L2 unless `media.webrtc.camera.allow-pipewire` is set (upstream default false); Chromium, ffmpeg, GStreamer and OBS speak V4L2 too. Android apps get no `/dev/video*` and can't create one (v4l2loopback needs root), so tawcroot answers the V4L2 calls itself. A PipeWire camera node was the alternative; it needs Firefox prefs, xdg-desktop-portal and a session D-Bus, none of which TAWC runs.

## Shape

```text
Linux app: open("/dev/video0"), ioctl(VIDIOC_*), mmap, poll
  -> tawcroot: device fd = AF_UNIX stream socket to /usr/share/tawc/camera.sock
  -> CameraServer (app process, share/camera.sock)
  -> PhoneCamera: Camera2 ImageReader (YUV_420_888) -> YuvGather -> I420
```

- `open()` of `/dev/video<N>` (N < 8, exact absolute path, not `O_PATH`/`O_DIRECTORY`) connects and handshakes. No server, or no camera N: `-ENOENT` and the path resolves as before.
- The device fd is the socket, moved to at or above `TAWCROOT_RESERVED_FD_BASE` (1000), where `close` and `mmap` trap. `ioctl` traps for every `'V'` command. `poll`/`select`/`epoll` on it are native: readable exactly when a frame is waiting.
- Buffers are one memfd per device (a reserved fd, mapped by tawcroot too). The guest maps a buffer by its `m.offset` through the `mmap` trap; DQBUF reads the next frame from the socket straight into the oldest queued buffer.
- Per-process state: 16 open devices, 8 buffers each. A fork child or exec'd image that inherits the fd gets `ENOTTY` (the socket's own answer).

Emulated: `QUERYCAP` (driver `tawc`, card from the server, bus `platform:tawc-camera-N`), `ENUM_FMT`, `G/S/TRY_FMT`, `ENUM_FRAMESIZES`, `ENUM_FRAMEINTERVALS`, `G/S_PARM`, `ENUMINPUT`, `G/S_INPUT`, `REQBUFS` (MMAP only), `QUERYBUF`, `QBUF`, `DQBUF`, `STREAMON`, `STREAMOFF`. Controls answer `EINVAL` (none), everything else `ENOTTY`. Format is YU12 (planar I420) only, `bytesperline` = width; `TRY_FMT`/`S_FMT` snap to the nearest offered size and to YU12, as uvcvideo does. Not emulated: `read()` I/O, `USERPTR`/`DMABUF`, `EXPBUF`, `CREATE_BUFS`, events, `stat`/`access`/`readdir` of `/dev/video*` (Firefox only opens; Chromium lists `/dev`, so it won't see the device yet).

## Protocol

Little-endian, one stream connection per `open()`.

- Client to server, 24 bytes: `u32 op, a, b, c, d, e`.
  - `HELLO` (0): `a` = magic `0x4d435754` ("TWCM"), `b` = version 1, `c` = camera index.
  - `START` (1): width, height, fourcc (YU12), fps, credits (buffers already queued).
  - `CREDIT` (2): `a` more frames wanted (one per QBUF while streaming).
  - `STOP` (3).
- Server to client:
  - `INFO`, 256 bytes, the answer to HELLO: `u32 magic, status` (0 = the camera exists), `char card[32]`, `u32 n_sizes`, then 16 x `{u32 width, height, max_fps}`, then 20 reserved bytes.
  - Frame header, 24 bytes: `u32 kind` (1 FRAME, 2 STOPPED), `u32 length`, 8 reserved bytes, `u64 timestamp_ns` (CLOCK_MONOTONIC, 0 = unknown). A FRAME is followed by `length` bytes.

The server sends at most one frame per credit, so only the queued buffers' worth of frames is ever in flight and a slow reader doesn't build latency. `STOP` is answered with `STOPPED` after any frames already sent; the client drains to it. Closing the socket ends the session. tawcroot gives up on a message that stalls for 2 s and fails the device with `EIO` from then on.

## App side

`CameraServer` runs while Settings, Camera, "Camera for Linux apps" is on (default off; ticking it asks for `CAMERA`, a denial unticks it), started from `TawcApplication` and the Settings switch; it needs no guest. It accepts only peers with the app's uid. Devices, in order: the first front camera, the first back camera, then external (USB) cameras; debug builds append the test pattern (`TestPatternSource`). Without the permission there are no devices. The list is cached for 2 s because Linux apps reopen every node several times per enumeration.

Each connection has a reader thread; frames are sent from the source's thread through the `Stream` interface (`CameraSource.kt`), one per credit and no faster than the requested rate.

`PhoneCamera` opens its Camera2 device exactly while some stream is running (`TEMPLATE_RECORD`, continuous-video AF, an AE range up to the requested rate, down to 10 fps or so in low light), at the camera's size nearest the largest stream's, capped at 1920x1080 and 30 fps capable sizes. Every stream converts the shared images to its own size, so two clients of one camera both work. Offered sizes: 1280x720 (the default), 640x480, 1920x1080, 640x360, 320x240 at up to 30 fps, those the camera has enough pixels for.

`YuvGather` does rotation, crop or fit, and nearest-neighbour scaling as one table-driven gather per plane. The rotation follows how the phone is held (`DeviceOrientation`, an `OrientationEventListener`, so a locked screen rotation doesn't matter; lying flat keeps the last value), with Camera2's JPEG_ORIENTATION rule, front cameras not mirrored (call apps mirror their own self-view). External cameras don't turn with the phone. When the upright picture has the output's orientation it fills the frame with a centre crop; a portrait picture (phone held upright) goes into landscape output whole, with black bars.

Android only gives the camera to a foreground app. When TAWC isn't visible, or another app takes the camera, the device is lost: streams get black frames (from 500 ms without a camera frame, at 10 fps) and the camera is reopened every 2 s until it works. The privacy indicator therefore shows exactly while a Linux app streams and TAWC can see the camera.

## Next

- Keep the camera (and the microphone) working with TAWC in the background, as they already do while the Android screen is shared (notes/screen-sharing.md): the session service would need the `camera` and `microphone` foreground types, started from the foreground with the permissions granted.
- A stream that starts larger than the one the camera opened for gets upscaled until the camera reopens; reconfiguring on the fly would fix it.
- Portrait framing choices (crop instead of bars) could become a setting.

## Testing

`tawcroot/tests/hosted/test_v4l2.c` runs the handlers against a fake server (formats, buffers through the mmap trap, frames, STREAMOFF's drain, blocking DQBUF); `test_filter.c` covers the new mask and range predicates; `app/src/test/.../camera/YuvGatherTest.kt` checks every rotation, crop, fit and scaling against a source with distinct samples and NV21-style chroma. On a device: enable the setting, open a camera test page in Firefox (`about:webrtc` or any getUserMedia test), or in a distro shell `v4l2-ctl --all -d /dev/video0` and `ffmpeg -f v4l2 -i /dev/video0 -frames 1 out.png`. `adb logcat -s tawc` shows one line per camera open, close or loss.
