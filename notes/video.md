# Hardware video in Firefox and Zen

Firefox can't reach Android's MediaCodec, so it decodes and encodes video on the CPU. A Firefox media plugin (GMP, loaded through `MOZ_GMP_PATH`) can hand it over to a service in TAWC. Tried 2026-12-23 for both directions and dropped; nothing of it is in TAWC.

## Encoding for H.264 calls: tried and dropped (2026-12-23)

The prototype worked: plugin process, `/usr/share/tawc/video.sock`, pictures as NV12 in a sealed memfd, MediaCodec in the app, OpenH264 from the user's profile as the way back. It saves nothing. Galaxy S23, Zen 1.27.1b, a loopback call at 720p30 and 1500 kbit/s, 20 s each, headless, plugged in, three runs each:

| | Hardware | OpenH264 |
|---|---|---|
| Browser, TAWC and codec service, CPU ms/s (median) | 2178 2237 2469 (2237) | 2175 2291 2501 (2291) |
| Whole phone, Mcycles/s (median) | 5626 5642 6038 (5642) | 5442 5644 4918 (5442) |

- Encoding is a small part of a call: OpenH264 needs about 250 to 320 ms of the 2300. Copying the picture, the binder calls and the codec service cost about as much. Outside the browser the same codec had looked twice as cheap as OpenH264.
- Power was not measured: with no CPU saved, the video chip's own power only comes on top.
- The Lenovo tablet's encoder takes 32 ms a picture and was never a candidate.

Worth knowing for another try: Firefox has no way back from a failing plugin. A new frame rate costs a key frame each time on the S23 (9 instead of 1 in 8 s). R8 removes a `LocalSocket` field nobody reads, and its finalizer closes the socket (release.md).

## Decoding: tried and dropped (2026-12-23)

The reason that decides it, for every device (Firefox 162.0.2; its main branch had the same code):

- Firefox asks a plugin for a page's videos only with `media.gmp.decoder.preferred`. That pref covers all codecs, and OpenH264 always announces H.264. With VP9 alone in our plugin, H.264 videos go to OpenH264, and one with B-frames ends in a media error. So never set that pref.
- With H.264 in our plugin as well, seeking breaks: `GMPVideoDecoder` sorts pictures in `mReorderQueue` and does not empty it in `Flush()`. After seeking back, pictures come in the wrong order and the last ones are missing. A plugin can't empty it, and after an error from a plugin the next decode is fatal.
- A plugin gets one packet at a time, and what is still in the codec at the end is lost.

What it would have to gain, from probes outside the browser (whole system, estimates from few runs, plugged in):

- Lenovo tablet (MT8797): nothing. 720p30 costs 18.5 to 25.1 million cycles a picture in hardware, 13.1 to 16.9 in FFmpeg; 1080p30 falls behind, or needs clocks that cost 1.8 times FFmpeg's cycles.
- Galaxy S23: a lot. VP9 720p30 440 to 820 million cycles per second against 1030 to 1500, 1080p30 450 to 890 against 1870. H.264 gave no usable system numbers, the phone was busy. In Zen 1.27.1b itself the VP9 clip ended with a media error after 24 packets, not looked into. For scale: Zen's decoding process needs 416 ms of CPU per second for VP9 1080p30.

To try again, Firefox would have to choose plugins per codec, or empty that queue.
