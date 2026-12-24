# Camera

Linux apps see the phone's cameras as webcams at `/dev/video0` and up, served by tawcroot's V4L2 emulation (`tawcroot/src/v4l2_emu.c`) from the app's camera server (`app/src/main/java/me/phie/tawc/camera/`). Goal: video calls (Teams in Firefox). Others in a call see the camera only if Firefox can encode what the site asks for: notes/firefox.md, "OpenH264". Status, 2026-12-10: verified on the S23 in Firefox, first with a test pattern, then with the Camera2 sources; landscape came out upside down there (the phone's turn was added with the wrong sign), fixed in release 1.0.1 (`PhoneCamera.uprightTurn`, `UprightTurnTest`) and confirmed on the phone.

## Why V4L2

Firefox on Linux captures through V4L2 unless `media.webrtc.camera.allow-pipewire` is set (upstream default false); Chromium, ffmpeg, GStreamer and OBS speak V4L2 too. Android apps get no `/dev/video*` and can't create one (v4l2loopback needs root), so tawcroot answers the V4L2 calls itself. A PipeWire camera node was the alternative; it needs Firefox prefs, xdg-desktop-portal and a session D-Bus, none of which TAWC runs.

## Shape

```text
Linux app: open("/dev/video0"), ioctl(VIDIOC_*), mmap, poll
  -> tawcroot: device fd = AF_UNIX stream socket to /usr/share/tawc/camera.sock
  -> CameraServer (app process, share/camera.sock)
  -> PhoneCamera: Camera2 ImageReader (YUV_420_888) -> YuvGather -> I420, in the Linux app's buffer
```

- `open()` of `/dev/video<N>` (N < 8, exact absolute path, not `O_PATH`/`O_DIRECTORY`) connects and handshakes. No server, or no camera N: `-ENOENT` and the path resolves as before.
- The device fd is the socket, moved to at or above `TAWCROOT_RESERVED_FD_BASE` (1000), where `close` and `mmap` trap. `ioctl` traps for every `'V'` command. `poll`/`select`/`epoll` on it are native: readable exactly when a frame is waiting.
- Buffers are one memfd per device (a reserved fd, mapped by tawcroot too). The guest maps a buffer by its `m.offset` through the `mmap` trap. STREAMON hands the memfd to the server, which writes each frame straight into the oldest queued buffer, so a picture is written once; DQBUF then reads only its 24-byte header. The memfd is sealed against shrinking and the server maps no other, because a page gone from under it would kill TAWC (SIGBUS). A server that can't map it sends the frame over the socket instead, and DQBUF reads it into the same buffer.
- Per-process state: 16 open devices, 8 buffers each. A fork child or exec'd image that inherits the fd gets `ENOTTY` (the socket's own answer).

Emulated: `QUERYCAP` (driver `tawc`, card from the server, bus `platform:tawc-camera-N`), `ENUM_FMT`, `G/S/TRY_FMT`, `ENUM_FRAMESIZES`, `ENUM_FRAMEINTERVALS`, `G/S_PARM`, `ENUMINPUT`, `G/S_INPUT`, `REQBUFS` (MMAP only), `QUERYBUF`, `QBUF`, `DQBUF`, `STREAMON`, `STREAMOFF`. Controls answer `EINVAL` (none), everything else `ENOTTY`. Format is YU12 (planar I420) only, `bytesperline` = width; `TRY_FMT`/`S_FMT` snap to the nearest offered size and to YU12, as uvcvideo does. Not emulated: `read()` I/O, `USERPTR`/`DMABUF`, `EXPBUF`, `CREATE_BUFS`, events, `stat`/`access`/`readdir` of `/dev/video*` (Firefox only opens; Chromium lists `/dev`, so it won't see the device yet).

## Protocol

Little-endian, one stream connection per `open()`.

- Client to server, 24 bytes: `u32 op, a, b, c, d, e`.
  - `HELLO` (0): `a` = magic `0x4d435754` ("TWCM"), `b` = version 2 (nobody checks it), `c` = camera index.
  - `START` (1): width, height, fourcc (YU12), fps, credits (0 since version 2; before, the buffers already queued).
  - `CREDIT` (2): `a` more frames wanted, `b` = the buffer for it. One per buffer queued at STREAMON, then one per QBUF.
  - `STOP` (3).
  - `BUFFERS` (4), before START and only to a server of version 2: `a` = count, `b` = bytes from one buffer to the next, the memfd as `SCM_RIGHTS`. Valid until STOP.
- Server to client:
  - `INFO`, 256 bytes, the answer to HELLO: `u32 magic, status` (0 = the camera exists), `char card[32]`, `u32 n_sizes`, then 16 x `{u32 width, height, max_fps}`, `u32 version` (2; 0 from an older app), then 16 reserved bytes.
  - Frame header, 24 bytes: `u32 kind` (1 FRAME, 2 STOPPED, 3 PLACED), `u32 length`, `u32 index`, 4 reserved bytes, `u64 timestamp_ns` (CLOCK_MONOTONIC, 0 = unknown). A FRAME is followed by `length` bytes; a PLACED one is in buffer `index` already.

Both sides still work with an older partner, so it doesn't matter whether a Linux program outlives an app update: tawcroot with an older app is covered by the hosted tests, the app with an older tawcroot is by design only.

The server sends at most one frame per credit, so only the queued buffers' worth of frames is ever in flight and a slow reader doesn't build latency. `STOP` is answered with `STOPPED` after any frames already sent; the client drains to it. Closing the socket ends the session. tawcroot gives up on a message that stalls for 2 s and fails the device with `EIO` from then on.

## App side

`CameraServer` runs while Settings, Camera, "Camera for Linux apps" is on (default on since 1.48.0; `CAMERA` is asked for when an app first streams, or by ticking it), started from `TawcApplication` and the Settings switch; it needs no guest. It accepts only peers with the app's uid. Devices, in order: the first front camera, the first back camera, then external (USB) cameras; debug builds append the test pattern (`TestPatternSource`). They are listed without the permission too, or no app would ever get to ask; until it is given a stream is black. The list is cached for 2 s because Linux apps reopen every node several times per enumeration.

Each connection has a reader thread; frames are painted and sent by the source's thread through the `Stream` interface (`CameraSource.kt`), one per credit and no faster than the requested rate. `Pace` keeps that rate by a schedule, not by a smallest gap: up to 1.49.x a gap of 90% of the interval threw away every picture that followed a late one, so programs got about 21 of the camera's 30 pictures per second, and 15 when they asked for 20. Painting happens under the session's lock, so STOP never unmaps a buffer that is being written.

`PhoneCamera` opens its Camera2 device exactly while some stream is running (`TEMPLATE_RECORD`, continuous-video AF, an AE range up to the requested rate, down to 10 fps or so in low light), at the camera's size nearest the largest stream's, capped at 1920x1080 and 30 fps capable sizes. Every stream converts the shared images to its own size, so two clients of one camera both work. Offered sizes: 1280x720 (the default), 640x480, 1920x1080, 640x360, 320x240 at up to 30 fps, those the camera has enough pixels for.

`YuvGather` does rotation, crop or fit, and nearest-neighbour scaling as one gather per plane: a sample comes from `rows[y] + cols[x]`. Kotlin makes those tables when the geometry changes; `compositor/src/camera_frame.rs` carries them out, straight from the camera's planes. Evenly spaced columns (no turn or half a turn at the same size) become row copies and vector loops, quarter turns go in tiles of 32 columns, and U and V are read together. Measured on the Lenovo tablet at 1280x720, turn 270, CPU per picture on its fast cores: 1.1 ms for `getPlanes` (Android locks the buffer), 1.6 ms for the conversion, 1.0 ms for `close`, 4.4 ms for the whole thread at 30 per second; about twice that on slow or low-clocked cores. Lock and unlock are the driver's and can't be avoided when the CPU reads the picture; one the program doesn't want is closed without them. The buffers are cached memory. The loop in Kotlin remains for what native code refuses (planes that aren't direct buffers, different strides for U and V). The rotation follows how the phone is held (`DeviceOrientation`, an `OrientationEventListener`, so a locked screen rotation doesn't matter; lying flat keeps the last value, and before the first one the display's rotation counts), with Camera2's JPEG_ORIENTATION rule, front cameras not mirrored (call apps mirror their own self-view). External cameras don't turn with the phone. When the upright picture has the output's orientation it fills the frame with a centre crop; a portrait picture (phone held upright) goes into landscape output whole, with black bars.

A stream keeps the camera while TAWC is in the background (notes/session-service.md "Microphone and camera"). When another app takes it, or Android refuses it, the device is lost: streams get black frames (from 500 ms without a camera frame, at 10 fps) and the camera is reopened every 2 s until it works. The privacy indicator therefore shows exactly while a Linux app streams and TAWC has the camera.

## Next

- A stream that starts larger than the one the camera opened for gets upscaled until the camera reopens; reconfiguring on the fly would fix it.
- Portrait framing choices (crop instead of bars) could become a setting.

## Testing

`tawcroot/tests/hosted/test_v4l2.c` runs the handlers against a fake server (formats, buffers through the mmap trap, frames in place and over the socket, STREAMOFF's drain, blocking DQBUF); `test_filter.c` covers the new mask and range predicates; `app/src/test/.../camera/YuvGatherTest.kt` checks every rotation, crop, fit and scaling against a source with distinct samples and NV21-style chroma; the tests in `camera_frame.rs` (`rustc --edition 2021 --test`) compare the native way with the conversion of 1.49.0 for all turns, strides and sizes. On a device: enable the setting, open a camera test page in Firefox (`about:webrtc` or any getUserMedia test), or in a distro shell `v4l2-ctl --all -d /dev/video0` and `ffmpeg -f v4l2 -i /dev/video0 -frames 1 out.png`. `adb logcat -s tawc` shows one line per camera open, close or loss.
