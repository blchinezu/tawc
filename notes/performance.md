# Performance: what is known, what was tried, how to measure

Results of the rounds between 1.8.0 and 1.21.2 (2026-12-14 to 2026-12-16) on the Lenovo Tab P11 Pro Gen 2 (Mali-G77, four slow and four fast cores, Android 13, panel fixed at 120 Hz), unless noted. How the kept parts work: [rendering.md](rendering.md) "Frame clock", [launcher.md](launcher.md), [text-input.md](text-input.md) "The keyboard waits for a tap". Background power: [battery.md](battery.md). Chromium: [gpu-programs.md](gpu-programs.md). The full run logs are in git history (`performance.md` in `plans/`, up to 1.49.0).

The round of 2026-12-23 has its own section below; "Where it stands" and "Facts to plan with" are from before it.

## Where it stands

| Measure (Firefox) | 1.8.0 | After the round |
|---|---|---|
| Fling replay: new pictures shown, share of the refreshes the page moved | 83% | 95 to 96% |
| Fling replay: pictures held for two refreshes, per run of about 11,500 | about 1,640 | about 270 |
| 720p60 video: frames TAWC draws per second | 120 | 60 to 72 |
| Warm launch from the tile to first paint | 2.1 to 2.2 s | 1.7 s |
| Still page | 0 frames, 0% CPU in the compositor thread | the same |

The missing 4 to 5% of a fling is Firefox not making a frame while the page's own scripts keep a core busy.

## Facts to plan with

- A TAWC frame reaches the display about 24 ms (three refreshes) after the vsync it was drawn for. An app's frame is on screen about 34 ms after its commit.
- TAWC's draw: 1.8 ms of wall time (p50; p95 3.2), 2.5 to 5 ms of CPU over all its threads.
- Firefox needs about 5.5 ms of CPU and 4 ms of GPU per frame. Waiting for its own GPU on one thread capped it at 105 frames per second.
- YouTube, 720p60 VP9 in software: decoding 117% of a core, Firefox's compositing about 140%, the page about 160%, TAWC 81% (1.8.0). Decoding is a quarter of the cost of video.
- A path call through tawcroot costs 5 to 8 us on a fast core and 28 to 47 us on a slow one (since 1.53.0, table below), about ten times a native call; about 4 us of it is the trap. A blocking socket send costs 25 us (16 before upstream's signal-safe handoff), a non-blocking one 18.
- Of a launch, TAWC's part before the program exists is 80 to 170 ms. Firefox then takes 1.5 to 1.8 s to its window and 0.4 to 0.7 s to first paint.
- During flings Android holds every CPU cluster near 1.1 GHz although 2.6 GHz is there. Nothing unprivileged raises it: `uclamp.min` through `sched_setattr` is accepted and ignored, the ADPF hint HAL is missing, schedtune needs root.
- One or two of the fast cores are parked at any time.
- Power, unplugged, brightness 91 of 255: Android's home 1.5 W at 120 Hz and 1.14 W at 60 Hz, fling scrolling 5.3 W, 720p video 3.0 W, screen off with a session alive 0.1 W. 120 Hz costs 330 to 390 mW whatever is on screen.
- A still page in Firefox costs what the same engine costs as an Android app (+26 mW on a static page, +47 mW on YouTube's results, both inside the spread). Android's home is simply the cheapest screen; every app adds 90 to 200 mW.

## Kept

| Change | Where | Result |
|---|---|---|
| The app's GPU fence goes to the compositor instead of being waited for in the app | `android_wlegl` v3, libhybris's EGL platform | Firefox makes 96% of the needed frames instead of 88%; alone, only 87.5% are shown |
| A finished frame waits for the next refresh instead of replacing one not drawn yet | `frame_queue.rs` | shown equals made (95 to 96%), no frame lost, no extra delay in the steady state |
| No draw and no swap when nothing on screen changed | damage tracker per host | half the frames for a 60 fps video; no difference in measured power |
| A window that is behind gets its frame callback at once | `late_callback.rs` | Files +27% frames at the same CPU; Firefox and Chromium unaffected |
| A launched program runs on the fast cores for its first 5 s | `launch_boost.rs` | first paint about 0.4 s sooner (1.93 against 2.31 s) |
| Firefox keeps its compiled shaders on disk | `FirefoxDefaults` ([firefox.md](firefox.md)) | about 0.3 s at launch |
| The keyboard waits for a tap | `KeyboardGate` | no resize during launch |
| A tap on a running app's tile raises its window | `RunningApp` | no second start |
| Idle wakeups: ZeroTier's metrics thread, audio polling, the session bus's process scan | `zerotier/src/stubs/`, `AudioBridge`, `SessionBus` | the app's idle CPU from 7.1 to 1.1% of a core; no difference in measured power |

The first three together cost no measurable power: flings 5.33 against 5.20 W, video 3.00 against 3.02 W.

## Timing round of 2026-12-23

Late draw, a queue one frame shorter, fences looked at once per refresh, the finger's move first ([rendering.md](rendering.md) "Frame clock"). Tablet, 1.49.2, Zen scrolling for 10 s (about 1,200 frames), two rounds, each behaviour also switched off alone:

| | 1.49.0 (one run) | All on | All off | Queue not shortened | No late draw | Each fence wakes the loop |
|---|---|---|---|---|---|---|
| Compositor thread, ms of CPU per frame | 3.48 | 2.74 / 2.83 | 3.41 / 3.50 | 2.76 / 3.25 | 3.05 / 3.91 | 3.70 / 3.49 |
| App total, % of a core | 63.6 | 49.7 / 51.7 | 62.8 / 64.9 | 50.5 / 58.2 | 57.3 / 71.1 | 64.4 / 60.7 |
| App frame's arrival to the screen, p50 ms | 34.1 | 28.4 / 28.2 | 34.4 / 34.3 | 36.5 / 33.8 | 35.2 / 33.6 | 28.7 / 28.6 |
| App frames shown after 2 or more refreshes | 9 | 21 / 23 | 11 / 2 | 26 / 37 | 12 / 14 | 57 / 49 |

- The shorter delay needs the late draw and the shorter queue together; the lower CPU also needs the fences.
- The late frames were refreshes without a tick, not missed deadlines: every put-off draw that ended after the next vsync skipped it (time from vsync to screen stayed 24.0 ms at p99, but there were about 1,200 ticks where about 1,236 were due). The next vsync is now armed before the draw. With that (1.49.4, eight runs): 7 to 12 late frames, arrival to screen 26.4 to 29.0 ms, 2.3 to 3.3 ms of CPU per frame.
- Finger scrolling (three down-up swipes in about:support, two rounds): moves sent before their refresh's callbacks 794 and 803, without the wait 34 and 51. The wait takes 0.3 ms (p50), 1.2 at most; none came 36 and 14 times. Late frames about the same.
- The vsync thread posting its own next callback: 259 to 125 runs per second, 3.7 to about 3.3% of a core.

## The other parts of the 2026-12-23 round

Tablet, 1.49.0 against 1.49.2 to 1.49.8. "One run" marks numbers without a repeat.

| What | 1.49.0 | After |
|---|---|---|
| Starting `/bin/true` in tawcroot, fast core / slow core | 1.26 to 1.32 / 3.35 to 3.51 ms | 0.86 to 0.96 / 2.77 to 2.85 ms |
| 200 spawns, fast / slow core | 280 to 315 / 556 to 562 ms | 157 to 183 / 411 to 443 ms |
| Files: tap to session bus / to window | 134 to 148 / 593 to 625 ms | 44 to 73 / 556 to 595 ms |
| Chromium on its GPU route: first picture of a window, page stall at each menu | 0.86 to 0.92 s, about 770 ms (750 ms wait forced in the new build) | 0.25 to 0.26 s, none |
| `apt-get -s install` with TAWC's package cache | 3.43 s | 2.41 to 2.55 s (the first call of a session still builds the cache) |
| Camera at 30 pictures per second asked | about 21 | 29.8 |
| Video call with itself in Zen: pictures per 3 s, app / Linux CPU (one run) | 59 to 76, 35 / 142% | 82 to 90, 29 / 127% |
| Sharing a window: copy of one picture | 8.0 ms | 6.3 ms (one run) |
| Speaker to microphone delay | 341 ms | 197 to 202 ms |
| Sound threads during a call | 22.7% of a core | 21.0% (one run) |
| Plain playback, screen off, both routes in 1.49.6: app + Linux | 5.1 + 1.2% (older route) | 1.0 + 2.1% |
| Silent sound stream | open for as long as the program | closed after 10 s, back at the first sound |
| Idle process scan | about 280 ms of CPU | 16 ms |

Galaxy S23 Ultra (Android 16), 1.49.0 against 1.49.9 and 1.49.10, the same day, plugged in:

| What | 1.49.0 | After |
|---|---|---|
| Starting `/bin/true` in tawcroot, fast core / slow core | 1.60 / 4.26 ms | 1.37 / 3.59 ms |
| 200 spawns, fast / slow core | 274 / 742 ms | 224 / 552 ms |
| Files: tap to session bus / to window (without the first start) | 192 to 235 / 671 to 708 ms | 73 to 94 / 560 to 610 ms |
| Scrolling in Zen, 10 s: pictures that missed a refresh, app CPU | 14, 20, 21; 27.8 to 28.4% | 7, 9, 13; 24.5 to 28.6% |
| Camera alone, 720p / 480p at 30 asked | 22.7 / 20.1 | 29.6 / 29.6 |
| Video call with itself in Zen, 720p: pictures per 3 s, app CPU (one run) | 55 to 62, 14.5% | 85 to 89, 11.8% |

The same phone on 2026-12-25, everything since 1.50.0 (1.55.1, with the libraries of 1.55.2 where window buffers matter), each against the same thing switched off:

| What | Without | With |
|---|---|---|
| Zen with a small moving part: GPU load, ages of window buffers ([wsi-layer.md](wsi-layer.md)) | 6% | 3% |
| TAWC, small change in a window: GPU time per frame | 1.0 ms | 0.5 ms |
| Zen, small spinner: pictures per second ("Calm windows") | 120 | 60; finger scrolling stays at 120 |
| YouTube 60 fps in Zen, AV1 and `pbo-uploads` off: Zen's CPU | 1438 and 1446 ms/s | 1156 and 1188 |
| Files, icon view, 40 px per frame: icon shadow off | 83 and 84 frames/s, 8.0 and 7.5 ms CPU per frame | 112 and 110, 4.5 and 5.2 ms |
| Files, icon view, the GTK 4 module ([gtk4-lists.md](gtk4-lists.md)) | 105 to 107 frames/s, 33 to 34 late | 108 to 110, 13 to 21 late |
| Shared driver code: private memory of Files / Mousepad | 69.9 / 44.0 MB | 59.2 / 32.6 MB |
| SFTP over adb, 50 MB, put / get, server CPU per MB | 15.2 / 13.5 MB/s, 8.6 / 10.0 ms | 16.8 / 15.2 MB/s, 6.6 / 7.4 ms |

- tawcroot there, fast / slow core: stat 8.6 / 35 us, open and close 12.8 / 58 us, starting Python with ssl 40 / 107 ms.
- Zen's window buffers are compressed (UBWC): 9,613,312 bytes at 1080x2188, 9,539,584 would be plain.
- Performance hints (`APerformanceHint`) aren't worth building there: while a finger scrolls Zen, 99.5% of the pictures are on time, and TAWC is done 5.5 ms into the refresh (p99; 8.3 ms at 120 Hz).
- Measure playback on both routes in the same state: the same threads cost 1.7% with the screen on and 5.1% with it off, because the clocks differ.

## Tried and dropped

| Idea | Result |
|---|---|
| Draw later in the refresh, waiting for app frames still on the GPU (first attempt, 2026-12-15) | half a point more frames shown, and the delay to the screen didn't move: the queue settles one frame deep. The late draw of 2026-12-23 comes with a queue that gets shorter again ([rendering.md](rendering.md) "Frame clock") |
| Fast cores for the app in front, permanently | nothing while Firefox waited for its GPU, 1 point after the fence and queue changes |
| The compositor thread on the fast cores at nice -8 | 108 to 140 missed refreshes against 159 to 183 on 1.8.0: too little |
| Handing over the fence from libhybris's Vulkan platform | no gain: that platform presents after its own frame callback, when the GPU is done |
| `GSK_RENDERER=gl` for GTK 4 | slower than Vulkan: 17.8 against 10.7 ms from callback to commit in Files |
| `GTK_A11Y=none` for Files | inside the spread |
| A lookup cache for paths in tawcroot | would save 0.03 to 0.08 s of a Firefox start |
| Hardware video decoding for Firefox and Zen | costs more CPU than FFmpeg at 720p30 and falls behind at 1080p30 ([firefox.md](firefox.md) "Hardware video decoding") |
| Hardware H.264 encoding for calls in Firefox and Zen (S23) | no CPU saved in Zen: 2237 against 2291 ms/s, runs 300 apart ([video.md](video.md)) |
| Turning AV1 off in Firefox | same share of dropped frames at the quality YouTube picks; off since 1.54.0 for the CPU use |
| Chromium's GPU thread inside the browser process (`--in-process-gpu`) | smooth, but it burns CPU at rest and when hidden ([issue](../issues/chromium-gpu-process-gl-init-fails.md)) |
| Fast cores for all of TAWC during a launch | nothing |
| Package installs without any disk sync | not worth it: dpkg already runs with `force-unsafe-io`, and a sync of a small file costs 0.17 ms on the tablet, so its other 23 or so per package are about 4 ms |
| Less work per draw and dispatch (2026-12-23): GL debug mode off, no fence and flush before the swap, window cleanup once per refresh, windows fully covered by their opaque region drawn without blending | 3.41 and 3.50 ms of CPU per frame against 3.48 |

Merging upstream's blocking-call handoff and IPC broker (1.20.0) changed nothing measurable in an interleaved comparison except the socket send above.

## Second round of 2026-12-25

Lenovo tablet, 1.52.2 against the builds 1.52.3 to 1.53.1.

| What | Before | After |
|---|---|---|
| WebGL 2, one triangle on a full-window page (2560x1322), Zen / Firefox: pictures stay on the GPU ([firefox.md](firefox.md) "WebGL") | 34 to 40 frames/s, 51 ms of browser CPU per frame / not measured | 117 frames/s, 16 ms / 116 frames/s |
| Files, ten one-second finger swipes: the pointer leaves at the start of a swipe ([input.md](input.md) "Swipes") | 56 to 69 frames/s, 10 to 15 ms of CPU per frame | 74 to 99 frames/s, mostly 90 (nine runs), 5.9 to 7.3 ms |
| Chromium, the same swipes | 157% of a core | 129% |
| Private memory of Files after its start: shared driver code ([gpu-strategy.md](gpu-strategy.md) "Shared driver code") | 88 MB | 59 MB |
| Loading the GL driver, fast / slow core | 115 / 743 ms | 74 / 607 ms |
| tawcroot: stat 5 levels deep, fast / slow core | 12.0 / 54.8 us | 6.6 / 37.0 us |
| tawcroot: open and close, fast / slow core | 13.1 / 63.4 us | 8.2 / 46.9 us |
| tawcroot: access, fast / slow core | 10.5 / 46.9 us | 4.9 / 28.2 us |
| Starting Python with ssl, fast core | 105 ms | 76 ms |
| SFTP over adb, 60 MB, put / get ([remote-access.md](remote-access.md)) | 17 / 30 MB/s, server CPU 14.3 / 12.7 ms per MB | 38 / 48 MB/s, 9.2 / 3.2 ms per MB |
| `ssh ... cat`, 100 MB both ways (three runs) | 30 to 36 MB/s | 26 to 27 MB/s, but it no longer hangs |
| ZeroTier, two nodes on the PC, system calls per MB, send / receive ([zerotier.md](zerotier.md)); not measured on a device | 1361 to 1444 / 1392 to 1464 | 566 to 622 / 561 to 707 |
| First picture of a small EGL window: buffers made when needed | 1.5 to 2.1 ms | 1.1 to 1.3 ms |

Tried in the same round and left out:

- A single fullscreen window's buffer straight to Android (`ASurfaceTransaction_setBuffer` on a layer above the window's own, release by its fence). It worked, and the display hardware took the layer once the buffers had the `HW_COMPOSER` usage. TAWC used 1.2 to 2.4 ms less CPU per frame, but the programs lost: Android keeps a picture two refreshes longer than our own draw does, so three buffers run out (Zen under a finger 113 to 84 frames/s, Files 95 to 90). With five, Zen was back at 111, but the 8 ms shorter delay to the screen was gone again, Zen used 13.3 instead of 11.8 ms per frame, and each window had 28 MB more. In steady playback at 30 pictures per second the whole tablet used the same CPU (five rounds each, 1549 against 1577 MHz of busy cores). Without a finger on the screen Files scrolled 20% slower: MediaTek's scheduler looks for frame queues and saw none. GPU load and Adreno weren't measured.
- mimalloc for Files: 58 to 59 against 54 to 55 frames/s when it scrolls through 60 px of new rows per frame (six pairs), nothing under a finger (99 and 91 without, 102 and 83 with), the same memory. Not worth a package that every install needs and a preloaded library that all programs started from Files inherit. glibc's own settings (trim and mmap threshold, tcache) change nothing; jemalloc crashed Files at start both times.

## Power round for Zen, 1.54.0 (2026-12-25)

Tablet at 120 Hz, a normal Zen window, 1.53.1 against 1.54.0. Mc/s are million CPU cycles per second of the whole tablet from a perfetto trace (the tracer itself is 20 to 190 of them), 6 to 10 s per case, mostly one run.

| What | 1.53.1 | 1.54.0 |
|---|---|---|
| Small spinner in a page | 3923 Mc/s, 129 pictures per second | 1572 to 1664, 65 |
| Page that only asks for the next frame | 829 | 632 |
| Still page, an animated GIF downloaded | 1360, 21 pictures per second | 522, none |
| Finger scrolling | 5319, 118 pictures per second | 5427, 121 |
| YouTube 1080p60 | 6639 | 5097 and 5288 (1.54.2; 5159 with the same settings set by hand on 1.53.1). The first visit of a new profile took 6373: its databases, not the video |
| Local H.264 1080p60 | 5035 | 4813 |
| GPU per whole Zen picture, swap to done (p50) | 2.8 and 2.9 ms | 2.3 and 2.4 ms |

- **A spinner with `position: fixed`** stays at the full rate: such an element is a layer of its own in WebRender, and when its outline changes (it turns or moves) Zen reports the whole window as changed (`dirty_rects_are_valid`), so TAWC can't tell that it is small.
- Drawing compared pixel by pixel between the two versions: Files, LibreOffice Calc and a GTK 3 dialog over its window are identical; xterm's black scroll bar pixels, which let the background shine through before, are black now.
- Returning to a paused Zen: all 9 processes run again at once, about 0.15 s after the tap in Recents.

## Not tried


## Files (GTK 4)

Lenovo tablet, nautilus 51, GTK 4.24 with Vulkan, 2026-12-24. Files scrolled from inside (a preloaded library moves the list by a fixed step in every frame), so touch and fling don't blur the numbers; repeatable within 2 to 5%.

Up to then we took the limit for row measuring and restyling. That is true only while new rows come in. In every frame, new rows or not, about 9.5 ms went into the paint phase, half of it for one CSS rule of Files: `.view .nautilus-image { filter: drop-shadow(0px 1px 1px rgba(0,0,0,0.3)); }`. GTK 4 has no cache for filters: for every icon in sight it makes an offscreen image, draws the icon into it and blurs it, each time with its own render pass and Vulkan objects. TAWC turns that shadow off (`LinuxAppearance.FILES_ICON_RULE`, [appearance.md](appearance.md)); thumbnails keep their cheap `box-shadow`.

| Scrolling 40 px per frame | With the shadow | Without |
|---|---|---|
| Icons, folder of 559 files | 24 frames/s, 19.7 ms CPU per frame | 76 frames/s, 8.8 ms |
| List, folder of 5000 files | 29 frames/s, 24.1 ms | 49 frames/s, 17.1 ms |
| Icons, folder of 5000 files, only new rows | 8 frames/s, 83 ms | 17 frames/s, 49 ms |

The slow part left was then new rows coming in, and most of that was GTK filling cells again that it already had: [gtk4-lists.md](gtk4-lists.md). With TAWC's module for it (2026-12-25, 5000 files, 40 pixels per frame, only new rows, the same build with and without, two runs each): icon view 17 to 69 and 71 pictures per second (main thread 50 to 9.2 ms per picture), list view 45 and 56 to 74 and 80 (16.8 to 9.3 ms). What is left of it: [issue](../issues/files-gtk4-list-scrolling-slow.md). `GSK_RENDERER=gl` is no better without the shadow either, and `GTK_A11Y=none` gains 5%, about the spread.

## How to measure

Rules that came out of wrong verdicts:

- Baseline first, with a number that means the same on every build. SurfaceFlinger's missed frames don't: a compositor that draws the same picture twice looks smoother there.
- One change per trial, at least three runs a side, sides interleaved (A B B A). Launch and video differences between two series an hour apart were noise.
- Keep a change when it wins by more than twice the spread between runs and costs nothing measurable elsewhere.
- Check that the change under test arrived. The first test of a launch on fast cores said "no gain" because the pin never reached Firefox.
- CPU seconds mislead: with less to do the governor lowers the clock and the seconds go up. Neither a model with voltage per frequency nor the charger's current reading was right; only the unplugged battery is.

Tools:

| What | How |
|---|---|
| Frames drawn, new app frames shown, frames replaced unseen, commit to display | TAWC's counters: in the distro `touch /usr/share/tawc/frame-stats.start`, run the case, `touch /usr/share/tawc/frame-stats.stop`, read `/usr/share/tawc/frame-stats.txt` (`frame_stats.rs`). `touch /usr/share/tawc/frame-stats.whole` before the start makes TAWC draw whole frames until the stop, starting with one at once, for comparisons with its partial drawing |
| Frames Firefox made | `windowUtils.startFrameTimeRecording` / `stopFrameTimeRecording` through Marionette, or the Glean counter `wr.rendererTime`; they agree within 0.2% |
| What Android did with TAWC's frames | `dumpsys SurfaceFlinger --timestats` |
| Scrolling | replay the same recorded touch events on a fixed page; count only the time the page moves |
| Launch | logcat times from the splash Activity, Firefox's `Services.startup.getStartupInfo()`; force-stop TAWC first for a cold one |
| Video | a local 720p60 file in a loop; YouTube's player stops under automation |
| CPU and wakeups | `/proc/<pid>/task/*/stat` and `status` twice, a fixed time apart; `simpleperf` needs a profileable build |
| Power | `current_now` times `voltage_now` from `/sys/class/power_supply/battery` once a second, tablet unplugged, fixed brightness, screens interleaved, first seconds dropped; about 50 mW of spread is normal |

Before an unattended run raise `screen_off_timeout` (a screen that went off spoiled one series), and note the battery temperature.
