# Performance and battery plan (baseline: 1.8.0)

Status: proposal, nothing implemented. Written 2026-12-14 from a read-through of the 1.8.0-era code (reports in `tmp/perf-dive/`) and the measurements listed below. The 1.9.0 to 1.18.0 tuning series is set aside: it was tuned against a statistic that did not exist in 1.8.0, and it never proved itself against the baseline.

## Rules

- Baseline first. Every number we care about is measured on 1.8.0 before any change, with a tool that works on every build.
- One assumption per trial. Each trial is one change on top of the current kept state, measured against it in A-B-B-A order, at least 3 runs per side.
- Keep only what wins. A change stays if it beats the baseline by more than twice the run-to-run spread on its target metric and costs nothing measurable elsewhere. Otherwise it is reverted, and the result is written down here.
- Estimates below are napkin math. "Measured" means measured on the tablet; "code" means read in the code; "guess" means neither.

## What is known today

- Measured, 1.8.0, replay of 42 real flings on YouTube results (about 11,500 refreshes at 120 Hz): TAWC puts a frame on screen in 98.4% of refreshes. That number is not trustworthy as smoothness: 1.8.0 redraws on every client commit, including commits with no new picture (code: `compositor.rs:1159`, and libhybris sends a second empty commit per swap).
- Measured, 1.8.0: a TAWC frame reaches the screen 20.7 ms after TAWC submits it. 82% of frames sit 8 to 9 ms in Android's queue before being picked up, 11% are picked up at once. TAWC draws right after vsync, just too late for the pick-up it could have made and a full refresh early for the next one.
- Measured: TAWC's window asks Android for 120 Hz at all times.
- Measured on a later build, hardware facts: Firefox's render threads spend 40 to 90% of their time on the four little cores (about 4 times slower). TAWC's own draw takes 1.7 ms (p95 3.1). Firefox needs about 5.5 ms of CPU and about 4 ms of GPU per frame.
- Measured once: tile tap to Firefox's first window 1.8 s; the window was then sized 2560x761 and 10 s later 2560x1414.
- Not known: how many new pictures per second Firefox really gets on screen on 1.8.0, any launch time breakdown, any power figure. All power numbers below are estimates from public figures.

## Step 0: measuring kit and baseline (no change to TAWC)

| What | Tool | Output |
|---|---|---|
| New pictures per second while scrolling | Firefox's own frame counters (read through Marionette), replay of the recorded flings | frames produced per run, render time per frame |
| Frames on screen, queue delay | `dumpsys SurfaceFlinger --timestats` | missed refreshes, submit-to-screen delay |
| Which cores, wakeups, thread time | on-device `perfetto` scheduler trace, `/proc` per-thread counters | little-core share, wakeups per second, CPU ms per frame |
| Launch times | logcat timestamps, scripted tap, first frame of the new layer | cold app start, tile tap to first frame, window switch, return to home |
| Power | `current_now` and `voltage_now` sampled every second, unplugged, fixed brightness | mW for: dark static page, white static page, scrolling, 1080p30 video, terminal idle, app in background, screen off |
| tawcroot cost | its existing `perf/` benchmark built for the tablet, pinned to a big and a little core | ns per intercepted call |

Fixed workloads: the 42-fling replay, a light text page, typing in a GTK 3 editor, a terminal with a blinking cursor, a 1080p30 and a 1080p60 YouTube video, launching Firefox and Files cold and warm.

Two pieces need code but change no behaviour: a counter pair in the compositor (refreshes drawn, refreshes with a new client picture) so non-Firefox apps can be measured, and timestamps around launch steps. They go in first as "1.8.0 plus counters".

## Trials that need no build (run right after Step 0)

These prune the list before any code is written.

| ID | Assumption | Napkin math | Trial |
|---|---|---|---|
| Z1 | 1.8.0 cannot reach 120 new pictures per second in Firefox because the client waits for its own GPU before submitting | 5.5 ms CPU + 4 ms GPU wait on one thread = 9.5 ms per frame, above the 8.33 ms budget: at most 105 per second, and 60 if each frame just misses the tick | Read Firefox's frame counters during the replay. If it produces more than 115 per second, the assumption is dead |
| Z2 | Guest threads on little cores cost frames and launch time | A 5.5 ms frame becomes about 20 ms on a little core; a launch that is CPU-bound takes up to 4 times longer | `taskset` Firefox to the fast cores from a shell in the distro (same user as the app, so it also works on TAWC's own compositor thread); compare scrolling and launch time |
| Z3 | TAWC's compositor thread runs at default priority and sometimes lands on a little core | 1.7 ms draw becomes about 7 ms, enough to miss a refresh | `renice` and `taskset` that one thread, compare missed refreshes |
| Z4 | The panel stays at 120 Hz on a static page | 150 to 350 mW if true (public figures for 120 against 60 Hz) | `dumpsys display` after 10 s without touch; power on a static page at forced 60 and 120 Hz |
| Z5 | Linux apps keep full scheduling rights in the background | They are forked while TAWC is on top and nothing moves them (code) | `/proc/PID/cgroup` and CPU seconds per 10 minutes with TAWC in the background |
| Z6 | Firefox recompiles its shaders on every launch | No persistent shader cache reaches disk (code): 0.5 to 2 s of CPU per launch, hitches of 30 to 100 ms on first use | Test-only Firefox pref for its own shader disk cache, compare launch and first scroll. Needs your approval even as a test |
| Z7 | YouTube serves AV1 or VP9 and software decode is a large share of video power | 1080p30 VP9 about 20 to 25% of a big core, AV1 80 to 100%; no hardware decode exists in this stack (code) | Check the codec in "Stats for nerds", measure CPU and power; test-only pref to turn AV1 off. Needs your approval |

## Candidate changes

### Scrolling and display

| ID | Assumption | Napkin math | Needs | Keep if |
|---|---|---|---|---|
| S1 | Drawing only when a client delivered a new picture removes wasted work | Every empty commit costs a full-screen draw: 1.7 ms CPU plus about 1 ms GPU. A page that only re-arms its frame callback keeps TAWC at 120 draws per second, about 20% of a core and 150 to 350 mW (guess on how often this happens) | small compositor change | fewer draws for the same pictures, lower power on a static page |
| S2 | Handing the GPU fence to the compositor instead of waiting in the client lifts the 105 per second cap | CPU and GPU work overlap: 5.5 ms per frame on the render thread instead of 9.5 | libhybris and compositor change | Z1 confirmed first; then more new pictures per second in the replay |
| S3 | Drawing later in the refresh, just before Android's pick-up, and sending frame callbacks right after the draw | Removes the 8 to 9 ms queue wait for 82% of frames (measured) and gives the client the same full period to produce a frame. Risk: a late TAWC draw misses a refresh, so it needs the deadline Android reports | compositor change | submit-to-screen delay drops by 6 ms or more with no more missed refreshes |
| S4 | Fast-core placement for the foreground app and the compositor thread | From Z2 and Z3. Earlier manual pinning gave about 30% fewer missed frames on a later build, unproven on 1.8.0 | small change, per-app option as you asked | Z2 or Z3 shows a win first |
| S5 | Clients redraw the whole window for every small change because buffer age is always 0 and Firefox's damage is dropped (code) | No gain for scrolling. Caret blink or a small video: Firefox composites 3.6 megapixels, 1.5 to 2.5 ms GPU per frame. GTK 3: full repaint 10 to 40 ms CPU plus a 14.5 MB upload per frame, so typing lags | libhybris change | typing in a GTK 3 editor and a blinking caret cost less CPU and GPU |
| S6 | TAWC's own draw is heavier than needed: blending is on for opaque windows, a background is drawn under them, the whole screen is redrawn | 8 to 12 million pixels shaded per frame, 0.7 to 1.5 ms of the GPU the client also needs (guess) | compositor change | GPU time per frame drops, client frames arrive earlier |
| S7 | Touch reaches the client after its frame callback and Android's in-between samples are dropped (code) | Up to one refresh of extra lag while dragging: at 10,000 px/s that is about 80 px of error that changes from frame to frame | compositor and Activity change | measured touch-to-commit delay drops, dragging tracks the finger more evenly |
| S8 | Bypass TAWC's draw for a single fullscreen window by giving the client's buffer straight to Android | Removes 1.7 ms CPU, about 1 ms GPU and one queue stage. Largest gain on paper, largest risk; an earlier attempt exists and did not prove itself | large | only after S1 to S3 are settled |

### Launch and navigation

| ID | Assumption | Napkin math | Needs | Keep if |
|---|---|---|---|---|
| N1 | The soft keyboard pops up when a window appears and resizes it twice (code; matches the 761 then 1414 observation) | Each resize: relayout and repaint 50 to 200 ms, three buffers of 14.5 MB reallocated. Happens at launch and on every return to a focused text field | small change: keyboard only after a tap | no resize at launch, first frame earlier |
| N2 | Tapping the tile of a running app starts it again instead of bringing its window forward (code) | 0.5 to 1.5 s, up to 5 s of splash, against about 0.3 s for a task switch | small change | tile tap on a running app under 0.4 s |
| N3 | The first launch waits for the session bus to start | 150 to 500 ms cold (guess), cold again 20 to 40 s after the last app closes | start it when the home screen shows | first launch faster by the measured amount |
| N4 | Each launch runs tawcroot, `env`, a login shell with profile scripts and a probe before the program | 40 to 150 ms per launch (guess); 4 to 6 process starts at 0.7 to 1.5 ms each on a big core, 3 to 6 ms on a little one | launcher change | spawn-to-exec time drops |
| N5 | The audio stack starts next to the first app and competes with it | 100 to 300 ms of contention at first launch (guess); also an idle cost, see B5 | start on first use of sound | first launch faster, no audio regression |
| N6 | Path lookups in tawcroot probe every directory level for symlinks with no cache (code) | Firefox cold start: 8,000 to 20,000 path calls at 6 to 13 us each on a big core, 0.2 to 0.6 s of wall time, 2 to 3 times that on little cores | tawcroot change | Firefox cold start faster by 0.2 s or more |
| N7 | The home screen rescans all apps and rebuilds its grid on every return | 30 to 80 ms and 1 to 3 dropped frames per return, icons pop in | app change | no dropped frames returning home |
| N8 | Smaller waits: compositor cold start before the first window (30 to 150 ms), a scan of all installs on the compositor thread at first window (10 to 100 ms), no baseline profile (100 to 300 ms per cold app start), per-process patching of Android's libraries for every GL program (100 to 400 ms, guess) | each small, together 0.3 to 1 s on a cold launch | several small changes | measured one by one |
| N9 | Package installs sync every file to disk | 5 to 25 s per 5,000-file package (guess). Trade-off: an install interrupted by a crash can leave a broken package | one dpkg option | only if you accept the trade-off |

### Battery

| ID | Assumption | Estimate | Needs | Keep if |
|---|---|---|---|---|
| B1 | The 120 Hz request never follows content (code and measured) | 150 to 350 mW on a static page and during 24, 30 or 60 fps video, if Z4 confirms the panel really stays at 120 Hz | small change | lower power on static page and video, no slower scrolling start |
| B2 | A terminal tab keeps the screen on for as long as it is open (code) | 2 to 4 W whenever a terminal is left open | small change | screen times out with an idle terminal |
| B3 | Linux apps are never slowed or paused when hidden | Firefox on a news page: 75 to 335 CPU seconds per hour, 5 to 40 mW; much more for a busy page | optional per-app pause of hidden apps; risk for downloads and music | measured background CPU drops, nothing breaks |
| B4 | A scan of every process runs every 10 s for the whole session (code) | 2 to 30 mW | app change | thread CPU time drops |
| B5 | Audio starts for every session; a paused video that keeps its stream open keeps the tablet awake with the screen off | 150 to 350 mW screen off with an open stream; 3 to 7 mW of idle polling | app change | tablet sleeps with a paused video |
| B6 | Video is decoded on the CPU | 400 to 1,000 mW at 1080p30 above a hardware player. A hardware decoder bridge is a large project; turning AV1 off is cheap but is a Firefox setting | Z7 first | decided after Z7 |
| B7 | "Keep awake" also takes a low-latency Wi-Fi lock with no timeout | 50 to 150 mW while on | small change | lower power with Keep awake on |

Light pages on the OLED cost up to 1.5 to 2 W more than dark ones. That is content, not TAWC, and the Linux dark mode setting already covers it.

## Order

Revised 2026-12-14 after the no-build trials (see the results log).

1. Frame pipeline, measured with made / shown of demand on the fling replay. Baseline 1.8.0: 88%.
   - S2 fence to the compositor (expected: made 88% to about 96%).
   - S9 queue instead of replace, or S3 draw later (expected: shown rises from about 92% toward made).
   - S4 fast cores for the foreground app, per-app option (expected: about 3 more points, only after S2).
   - S1 draw only for new pictures and S6 a lighter draw: no change in shown expected, judged on TAWC's CPU per frame (2.5 to 5 ms today) and on video.
   - S7 touch before the frame callback, S5 partial redraw: after the above.
2. Launch, measured with `tmp/cmp/launchtime.sh`. Baseline: 2.1 to 2.2 s warm, 2.4 to 2.7 s cold to first paint.
   - Z6 shader cache pref (0.3 s, needs the user's decision to ship).
   - N6 path lookup cache in tawcroot and N8 GL stack loading: need the tawcroot benchmark on the tablet first.
   - N2 bring a running app forward, N1 keyboard only after a tap: behaviour fixes, small in time.
   - N3, N4, N5: at most 0.1 s together, last.
3. Battery.
   - B0 find what made Firefox and TAWC spin at rest (1.5 cores). First, because nothing else on the list is that large.
   - B3 hidden apps: move them out of the top-app group, optional pause.
   - B2 terminal keeps the screen on, B4 process scan, B5 audio, B7 Wi-Fi lock.
   - B1 is moot on this tablet (120 Hz forced in Android settings).
   - Power in mW per scenario still to measure: needs the tablet unplugged during the runs.
4. Large bets, decided after the above: S8 bypass TAWC's draw, B6 hardware video decode (decode is only a quarter of video cost).

## What does not look worth chasing

- tawcroot at steady state: under 1.5% of a big core at 50,000 system calls per second, about 1% of a frame. It matters for launch (N6), not for smoothness.
- The buffer handoff between app and compositor: zero copy, textures cached per buffer.
- The cost of calling Android's GL from Linux programs: 3 to 15 ns per call.
- The compositor when nothing moves: 4 wakeups per second.
- The splash screen: no minimum display time, hands over on the first real frame.
- Notifications, clipboard, Remote access when off, camera when unused.

## Baseline source

Done 2026-12-14. Commit `7651e9c7` on `phone` is 1.8.0; built in Docker it gives the same APK as `tawc-v1.8.0-timezone-v8.apk`, byte for byte. The 1.9.0 to 1.18.0 experiments are on local branch `perf-experiments-1.18.0` (libhybris changes as `parked/libhybris-1.18.0.patch`). Trial builds take versions above 1.18.0.

Not in 1.8.0 and not a performance item: the 1.10.0 workaround for Files (GTK 4) crashing on menus on Mali (`GSK_RENDERER=gl`). It is on the parked branch.

## Results log

Each entry: what was tried, the numbers, the verdict. Runs are the 42-fling replay on the YouTube results page unless noted.

Metrics, all version independent:

- **Made:** frames Firefox rendered, from its own frame-interval recording (`windowUtils.startFrameTimeRecording`) and its Glean counter `wr.rendererTime`; both agree within 0.2%.
- **Demand:** time the page was moving (intervals under 100 ms) divided by the refresh period. The page moves for almost the whole replay (4 to 17 pauses), so demand is about 11,400 to 11,700 frames per run.
- **Shown:** new pictures that reached the screen. On 1.8.0 this is at most "made". On builds with TAWC frame statistics it is made minus "replaced unseen".
- **Android frames, missed:** SurfaceFlinger's count for TAWC's layer. Includes repeats of the same picture, so it is not a smoothness number: on 1.8.0 about 1,300 of 11,600 Android frames per run are repeats, drawn because Firefox committed without a new buffer.

Tools: `tmp/cmp/run.sh` (one run), `tmp/cmp/ft.py` (made, demand, gaps), `tmp/cmp/sum.py` (Android and Glean), `tmp/cmp/pin.sh` (pinning by hand from inside the distro).

### Where 1.8.0 and 1.18.0 really stand

| Build | Runs | Made per second | Made of demand | Shown of demand | Gaps of 2 refreshes | Gaps of 3+ |
|---|---|---|---|---|---|---|
| 1.8.0 | U3, U4 | 105.3 / 106.4 | 87.8 / 88.7% | at most the same | 783 / 735 | 82 / 83 |
| 1.8.0, Firefox on fast cores | F3, F4 | 106.2 / 106.5 | 88.5 / 88.8% | at most the same | 677 / 673 | 77 / 69 |
| 1.18.0, fast cores off | B10, B11 | 114.4 / 115.1 | 95.4 / 96.0% | 91.9 / 92.2% | 465 / 527 | 89 / 69 |
| 1.18.0, Firefox on fast cores | BF1, BF2 | 116.2 / 116.2 | 96.9 / 96.8% | 94.6 / 95.0% | 378 / 323 | 80 / 77 |

Eight more 1.8.0 runs and three more 1.18.0 runs with the Glean counter only give the same frame counts (1.8.0: 10,178 to 10,359 per run; 1.18.0: 10,846 to 11,156).

- The morning comparison (missed refreshes 165 to 214 for 1.8.0 against 382 to 487 for 1.18.0) was wrong as a verdict: it counted 1.8.0's repeated pictures as good frames.
- Pictures missing on screen: 1.8.0 about 12%, 1.18.0 about 8%, 1.18.0 with fast cores about 5%.
- None of the three is smooth. A user sees every missing picture as a hitch; 5% is still about 6 hitches per second while flinging.

### Z1: Firefox on 1.8.0 cannot reach 120 new pictures per second. Confirmed.

- 1.8.0's interval histogram is one broad peak at 8 to 10 ms, mean 9.5 ms. Firefox is not locked to the refresh; it runs back to back at CPU time plus GPU wait per frame (estimated 5.5 + 4 ms), which caps it at 105 to 106 per second.
- Firefox starts rendering 6.0 ms after vsync on 1.8.0 and 1.65 ms after on 1.18.0, where the render thread no longer waits for the GPU.
- Verdict for S2 (fence to the compositor): worth trialing on its own. On 1.18.0, which has it together with the frame wait, made rises from 88% to 96% of demand; but 380 to 440 frames per run then arrive too late and are replaced unseen, so shown is 92%. The late arrivals are the next target (S3, S4, and a new candidate S9 below).

### Z2, Z3: fast cores. No gain on 1.8.0, about 3 points once the GPU wait is gone.

Pinning done by hand with `taskset` from inside the distro: Firefox's whole session to cores 4 to 7, TAWC's compositor and vsync threads to cores 4 to 7 at nice -8, both, or neither.

| Setup on 1.8.0 | Runs | Firefox frames per run | Missed (no TAWC frame) |
|---|---|---|---|
| Nothing pinned | U1 to U4 | 10,178 / 10,359 / 10,288 / 10,192 | 159 to 183 |
| Firefox pinned | F1 to F4 | 10,182 / 10,299 / 10,179 / 10,217 | 141 to 195 |
| Compositor pinned, nice -8 | C1, C2 | 10,092 / 10,200 | 108 / 140 |
| Both | FC1, FC2 | 10,255 / 9,974 | 206 / 278 |

- 1.8.0, Firefox pinned: render time drops from 3.7 to 3.5 ms and render start from 5.9 to 4.8 ms after vsync, but the frame count does not move, because the GPU wait sets the pace.
- 1.18.0, Firefox pinned: shown rises from 92% to 95% of demand, replaced unseen falls from 386 / 439 to 273 / 225. So S4 is worth about 3 points, but only after S2.
- Compositor thread pinned on 1.8.0: missed refreshes 108 / 140 against 159 to 183, submit-to-screen delay 18 to 19 ms against 20.7. Too small to keep on its own; retest with S3.
- Side finding: the tablet parks fast cores. Affinity masks read back as cores 4, 5 and 7 (sometimes only 4 and 5) of 4 to 7, so one or two fast cores are offline at any time.

### New candidate from these results

| ID | Assumption | Napkin math | Needs | Keep if |
|---|---|---|---|---|
| S9 | A finished frame that arrives while an earlier one is still waiting to be shown should queue, not replace it (what Android's own buffer queue does) | 225 to 440 frames per run are replaced unseen on 1.18.0, 2 to 4% of demand; each is a hitch even though Firefox did the work. A one-deep queue shows them one refresh later instead, at the cost of one refresh of extra delay while the queue is full | compositor change, after S2 | shown rises to made; no growth in touch-to-screen delay over a fling |

### Launch baseline on 1.8.0 (Firefox from the home tile)

Times in ms after Android starts the splash Activity (logcat), with Firefox's own startup timestamps (`Services.startup.getStartupInfo()`). Cold: TAWC force-stopped first. Warm: TAWC alive, 45 s after Firefox was closed. Tools: `tmp/cmp/launchtime.sh`, `tmp/cmp/lt.py`.

| Run | TAWC app start | Host reserved | Firefox process exists | Window appears | First paint | Session restored |
|---|---|---|---|---|---|---|
| Cold c1, c2, c3 | 203 / 197 / 202 | 82 / 82 / 82 | 169 / 167 / 165 | 1,791 / 1,960 / 1,991 | 2,365 / 2,589 / 2,653 | 2,574 / 2,955 / 2,890 |
| Warm w1, w2, w3 | 66 / 68 / 52 | 81 / 61 / 101 | 108 / 81 / 131 | 1,585 / 1,712 / 1,640 | 2,134 / 2,115 / 2,209 | 2,334 / 2,362 / 2,413 |

- TAWC's own part before Firefox exists (splash, session bus, tawcroot, login shell) is 80 to 170 ms. N3, N4 and N5 can save at most about 0.1 s together: dropped to the bottom of the list.
- Firefox takes 1.5 to 1.8 s from process start to its window and another 0.4 to 0.7 s to first paint. That is where launch time is: tawcroot's path lookups (N6), core placement, shader compiles (Z6), loading the Android GL stack (N8).
- The keyboard resize (N1) happened in 4 of 6 launches. First paint came 574 to 662 ms after the window with it and 549 to 569 ms without: little time lost, so N1 is about the window jumping, not launch time.

### Z6: Firefox's shader disk cache. Confirmed for launch, about 0.3 s.

Firefox pref `gfx.webrender.program-binary-disk` (off by default on Linux) set to true; the cache appears under the profile's `shader-cache/`. Warm launches, ms after the splash start:

| Setup | Runs | Window appears | First paint | Window to first paint |
|---|---|---|---|---|
| Pref off | w1, w2, w3 | 1,585 / 1,712 / 1,640 | 2,134 / 2,115 / 2,209 | 549 / 403 / 569 |
| Pref on, cache filled | s1, s2, s3 | 1,617 / 1,631 / 1,822 | 1,934 / 1,800 / 2,082 | 317 / 169 / 260 |

- Verdict: keep candidate. To ship it TAWC's Firefox install script would have to write the pref, which is a decision for the user (notes/firefox.md: no Firefox settings shipped without approval). Not yet measured: hitches on first scroll after launch.

### Launch with TAWC pinned to fast cores. No gain seen.

TAWC's 62 threads pinned to cores 4 to 7 before the launch, so the launched program inherits the mask (inheritance not verified). Warm launches p1, p2, p3: window at 1,614 / 1,647 / 1,688 ms, first paint at 2,192 / 2,293 / 2,376 ms, against 1,585 to 1,712 and 2,115 to 2,209 unpinned. Launch already runs in Android's top-app group, so placement is not what makes it slow.

### Z4: the panel stays at 120 Hz. Confirmed, but it is the tablet's setting.

`dumpsys display` shows a user setting that forces a minimum of 120 Hz (`PRIORITY_USER_SETTING_MIN_RENDER_FRAME_RATE`), so the panel runs at 120 Hz whatever TAWC asks. B1 (let the 120 Hz request follow content) cannot save anything on this tablet as it is set up; it would matter only on devices left on adaptive refresh.

### Idle cost on 1.8.0: zero, as the code says. One unexplained exception.

`tmp/cmp/idle.sh`: Android frames for TAWC's layer plus CPU time per thread over 15 to 30 s.

- Static page, YouTube results page at rest, after flings, with Firefox's address bar focused: 0 frames from TAWC, compositor thread at 0% CPU. TAWC's background threads together use about 4% of a core (session bus scan 1.3 to 2.5%, `tawc-startup` 1.2%, audio in and out 0.5 to 0.7% each).
- Exception, seen in two Firefox instances and not reproduced since: Firefox composited about 177 times per second on static pages (Wikipedia and a plain text page), TAWC redrew at 119 per second, and together they used about 1.5 cores (TAWC's compositor thread 57%, its Mali thread 20%, Firefox's Renderer 31% and WebRender backend 23%). None of my test hooks triggers it alone (test connection, frame recording, navigation, shell hook, Glean flush, flings). Open question B0: find the trigger; if it can happen in normal use it is the largest battery item on the list.
- S1 (draw only when a client delivered a new picture) would have cut TAWC's share of that case to zero if Firefox was committing without new buffers; unknown until reproduced.

### Z5: Linux apps keep the foreground boost in the background. Confirmed.

20 s after pressing Home: TAWC's own process is moved to Android's `foreground` group, but Firefox stays in `cpuset:/top-app` and `schedtune:/top-app`, the groups meant for the app on screen. With a YouTube results page open it keeps using about 14% of a core (content process 10%, timers 2.5%). So B3 has substance: hidden Linux apps run unthrottled and at top priority against whatever Android app is in front.

### Z7: turning AV1 off. No gain at the quality YouTube picks.

YouTube serves AV1 by default and VP9 with `media.av1.enabled=false`; at its automatic choice here (720p60) both drop the same share of frames (84 of 720 against 82 of 724 in the first 12 s). Only one clean CPU sample was possible, because the player stops with "Something went wrong" 10 to 30 s into playback under the test connection (probably YouTube's automation check, not confirmed).

VP9 720p60, 20 s, CPU as a share of one core:

| Part | Cost |
|---|---|
| Video decode (4 decoder threads) | 117% |
| Firefox compositing (Renderer 54%, WebRender backend 27%, Mali driver threads about 60%) | about 140% |
| Page and browser (content process 26%, the rest) | about 160% |
| TAWC (compositor thread 48%, its Mali thread 12.5%, the rest) | 81% |
| Total | about 5 cores' worth |

- Decode is about a quarter of the cost. Putting each video frame on screen, in Firefox and again in TAWC, costs more than decoding it. B6 (hardware decode) alone would not fix video; S1, S5 and S6 matter more for it.
- TAWC presented 95 frames per second for a 60 fps video: about 35 per second are redraws without a new picture (S1).
- Not kept: the AV1 pref. Both test prefs are back at their defaults.

### CPU cost per frame on 1.8.0

| Case | Android frames per second | TAWC compositor thread | TAWC total | Linux side total |
|---|---|---|---|---|
| Fling replay, YouTube results | 117 | 28.7% of a core (2.5 ms per frame) | 48% | 268% (page's content process 95%, Renderer 51%, Mali thread 36%, WebRender backend 18%) |
| VP9 720p60 video | 95 | 48% (5 ms per frame) | 81% | 416% |
| At rest | 0 | 0% | about 4% | about 1% (14% with a YouTube page open) |

- TAWC's draw costs 2.5 to 5 ms of CPU per frame, more than the 1.7 ms the plan assumed (that figure was wall time on a later build). S6 and S1 have more to gain than estimated.
- While scrolling YouTube, the page's own script and layout work takes a full core. That part is the website, not TAWC.

## Trial builds

Each trial is a build on top of the 1.8.0 commit, measured on the 42-fling replay (three runs each unless noted). Patches are kept in `tmp/trials/`, APKs in `tmp/apk/`. "Made" is Firefox's own frame recording; "shown" is TAWC's count of drawn refreshes that carried a new Firefox frame; both as a share of the refreshes Firefox was animating.

### T0, 1.19.0 counters: 1.8.0 plus frame counters, no change in behaviour

| Run | Made | Shown | Replaced unseen | New frame after 2 refreshes |
|---|---|---|---|---|
| T0-1 | 88.2% | 82.8% | 668 | 1,630 |
| T0-2 | 89.1% | 83.5% | 676 | 1,622 |
| T0-3 | 89.0% | 83.3% | 690 | 1,669 |

- The counters do not disturb the pipeline: made is the same as on plain 1.8.0 (88.3 to 88.9% in three more runs the same hour).
- 1.8.0 shows 83% of the needed pictures, not 88%: about 680 of the 10,270 frames Firefox makes per run are replaced by the next one before any refresh shows them. Firefox makes a frame every 9.5 ms on average against an 8.3 ms refresh, so two frames regularly land inside one refresh. This raises the value of S9 (queue instead of replace): it applies to 1.8.0 too.
- TAWC draws about 11,600 refreshes per run, 2,000 of them without a new picture (S1).
- TAWC's draw takes 1.8 ms (p50) and 3.2 ms (p95) of wall time, and is done 2.3 ms after vsync.

### T1, 1.19.1 fence: S2 alone (the app's GPU fence goes to the compositor)

libhybris hands the fence over with the attach (`android_wlegl` v3) instead of waiting for it; the compositor holds the commit until the fence signals. Nothing else from the parked series.

| Run | Made | Shown | Replaced unseen | New frame after 2 refreshes |
|---|---|---|---|---|
| T1-1 | 94.8% | 86.3% | 1,034 | 1,179 |
| T1-2 | 96.4% | 88.1% | 980 | 1,130 |
| T1-3 | 96.0% | 88.0% | 952 | 1,124 |

- Confirmed as napkin-mathed: made rises from 88 to 96% (106 to 115 per second).
- Shown rises only from 83 to 87.5%: about 1,000 frames per run are now replaced unseen. Three quarters of all frames are still on the GPU when a refresh starts and are ready 2.1 ms (p50) after it, so they sit right on the boundary and often pair up with the next frame.
- Verdict: keep, but it needs S9 or S3 to turn made into shown.

### T2, 1.19.2 queue: S9 on top of T1 (a frame waits for the refresh after its predecessor's instead of replacing it)

New module `frame_queue.rs`: a surface has at most one buffer commit "in flight" (let through, not drawn yet); later ones are held with a commit blocker and released one per drawn refresh. Surfaces not drawn for 4 refreshes (hidden, covered) never queue. `touch /usr/share/tawc/frame-queue.off` switches it off for comparisons.

| Run | Made | Shown | Replaced unseen | New frame after 2 refreshes |
|---|---|---|---|---|
| T2-1, T2-2, T2-3 (queue on) | 94.5 / 95.0 / 95.8% | 94.8 / 95.3 / 96.0% | 0 / 0 / 0 | 268 / 294 / 269 |
| Same build, queue off (2 runs) | 96.0 / 95.9% | 86.8 / 88.0% | 1,101 / 888 | 1,280 / 1,037 |
| Queue on, Firefox pinned to fast cores by hand (2 runs) | 96.4 / 96.5% | 96.6 / 96.7% | 0 / 0 | 200 / 182 |

- Shown now equals made: 95 to 96%, against 83% on 1.8.0. Hitches (a picture held for two refreshes) drop from about 1,640 to about 280 per run.
- No extra delay in the steady state: a frame's fence is ready about 2 ms after a refresh starts, so it was going to be drawn at the next refresh anyway; the queue only delays the frame that would otherwise have replaced an undrawn one.
- Fast cores (S4) are now worth about 1 point and 80 to 100 fewer hitches per run, not 3 points. Low priority.
- What is left (about 4%) is Firefox itself not making a frame: about 400 to 490 double intervals per run in its own recording, while the page's script work keeps a full core busy.
- Verdict: keep T1 and T2 together.

### T3, 1.19.3 wait: S3 on top of T2 (a tick waits for app frames still on the GPU before drawing). Not kept.

New counter in this build: time from an app frame's commit arriving to the display showing it (TAWC's own frame reaches the display 23.9 ms after its vsync, constant). The wait was switched by a file, so all runs are the same build.

| Setting | Made | Shown | New frame after 2 refreshes | App frame on screen after it arrived (p50 / p95) |
|---|---|---|---|---|
| Wait off (2 runs) | 93.7 / 95.2% | 94.0 / 95.5% | 283 / 300 | 33.8 / 36.5 to 40.5 ms |
| Wait up to 0.5 of a refresh (2 runs) | 95.5 / 95.7% | 95.8 / 96.0% | 248 / 230 | 34.0 / 36.1 ms |
| Wait up to 0.7 of a refresh (2 runs) | 95.8 / 96.1% | 96.0 / 96.4% | 230 / 202 | 33.9 / 36.0 ms |

- The assumption was that most frames, ready about 2 ms after a refresh starts, would be shown one refresh (8.3 ms) sooner. They are not: the display delay does not move. With the queue, the pipeline settles one frame deep after any late frame and stays there until Firefox itself skips a frame, so the frame the tick waits for is usually queued behind one that is already drawable.
- Smoothness gains about half a point and 60 fewer hitches per run: too little for the added timer logic.
- Verdict: not kept. The display-delay counter stays.
- Finding for later: 24 of the 34 ms are spent after TAWC has drawn (Android shows TAWC's frame three refreshes after its vsync). Only the large bet S8 (bypass TAWC's draw) or Android's frame timeline API could shorten that.

### Video test that works

YouTube's player errors out under the test connection, so video is measured with a plain file: Big Buck Bunny 720p 60 fps VP9 from Wikimedia Commons, opened directly in Firefox, muted, looping (`tmp/cmp/vid.sh`). It plays at 60 fps with almost no dropped frames (2 in 2,633).

On T2 (30 s): TAWC draws 120 refreshes per second for the 60 fps video, 44% of them identical to the one before; TAWC's compositor thread uses 41% of a core, TAWC in total 70%, the Linux side 259% (4 decoder threads 74%, Firefox's Renderer 25%, Mali threads 34%).

### T4, 1.19.4 skip: S1 on top of T2 (no draw and no swap when nothing on screen changed)

Each host keeps smithay's damage tracker for the last drawn frame; a tick whose elements show no damage against it is skipped (frame callbacks and presentation feedback still go out). A new or resized Android surface forces a draw. `touch /usr/share/tawc/frame-skip.off` switches it off.

| Case | Skip off | Skip on |
|---|---|---|
| 720p60 video, TAWC frames drawn in 40 s | 4,820 to 4,930 (120 per second) | 2,900 to 2,920 (one per video frame) |
| 720p60 video, frames Android composes in 30 s | 3,170 to 3,230 | 1,800 |
| 720p60 video, video frames dropped | 8 to 13 per 45 s | 8 per 45 s |
| Fling replay, shown | 94.8 to 96.0% (T2) | 94.5 / 95.2% |
| Fling replay, ticks skipped | 0 | 650 to 900 of 11,600 |
| At rest | 0 frames | 0 frames |
| Warm launch to first paint | 2,102 to 2,202 ms (T2) | 2,170 to 2,438 ms (5 runs, median 2,227) |

CPU energy for 45 s of video, two rounds each, from Android's per-app CPU time by frequency (`tmp/cmp/bs.sh`, model described below):

| | Skip off | Skip on |
|---|---|---|
| TAWC and Linux apps | 13.9 / 13.5 J | 9.4 / 11.7 J |
| Android system (SurfaceFlinger) | 3.4 / 3.2 J | 1.5 / 1.9 J |

- About 28% less CPU energy for video by the model, and half the frames for the GPU and for Android to compose (not in the model).
- CPU seconds alone mislead here: with the skip on, CPU time of the Linux side goes up (258% to 294% of a core) because the governor runs the cores slower. Every battery comparison from now on uses the frequency-weighted figure.
- Screenshots after a page change and after Home and back show the right content.
- Verdict: keep. Real power (mW) still to confirm with the tablet unplugged.

### Energy model used for battery comparisons

The tablet's power profile is empty (Android's own estimate says 0 mAh for CPU) and it cannot report current while on the charger. `tmp/cmp/bs.sh LABEL SECONDS` simulates an unplug for Android's battery statistics, reads CPU time per frequency for TAWC's uid (the app and every Linux process) and for uid 1000 (system, SurfaceFlinger), restores the battery state, and applies P = C x f x V squared, with V rising linearly from 0.55 V at a cluster's lowest frequency to 1.00 V at its highest and C = 100 (little cores) or 400 (mid and big cores). It is a model: good for comparing two runs, not an absolute number, and it leaves out GPU and display.

### Energy, 1.8.0 pipeline (1.19.0) against 1.19.4, same procedure

One fling replay (98 s) and two 45 s video runs per build, model energy in J (TAWC and Linux apps + Android system).

| Case | 1.19.0 (1.8.0 pipeline) | 1.19.4 (fence, queue, skip) |
|---|---|---|
| Fling replay | 147.6 + 10.3 | 157.3 + 10.2 |
| Fling replay, CPU seconds | 283 + 74 | 279 + 70 |
| Video | 9.3 + 1.9 / 9.0 + 1.7 | 11.3 + 2.0 / 11.0 + 1.9 |
| Video, CPU seconds | 144 + 43 / 146 + 41 | 135 + 28 / 135 + 27 |

- Flings: about 6% more model energy for 15% more pictures shown. CPU seconds are equal.
- Video: CPU seconds fall 13%, but the model says 20% more energy, because the little cores run at 1.24 GHz instead of 0.92 GHz. The model's voltage curve decides the sign here, so this is open: it needs real power readings with the tablet unplugged. Until then the battery effect of T1, T2 and T4 on video is unknown, not proven good.
- Open question: why the little cores run faster on the new pipeline while doing less. Suspect: Firefox's Renderer no longer sleeps in the GPU wait, so its load arrives in a different pattern.

### No-build trials, second round (on 1.19.4)

**Launch on the fast cores (S4 at launch). About 0.2 s.** Firefox's launcher command was wrapped in `taskset f0` in the test distro (affinity checked: cores 4 to 7).

| Warm launch | Window appears | First paint |
|---|---|---|
| Normal (5 runs) | 1,645 to 1,956 ms | 2,170 / 2,170 / 2,227 / 2,365 / 2,438 ms |
| On fast cores (4 runs) | 1,530 to 1,577 ms | 1,971 / 2,002 / 2,020 / 2,085 ms |

- The earlier "no gain" came from a test that never checked the pin had reached Firefox. The real gain is about 0.2 s and a much tighter spread.
- Candidate: start every launched program on the fast cores and release it a few seconds after its first frame. No option needed, short battery cost.

**tawcroot cost per path call (N6). Measured, smaller than estimated.** Shell loop inside the distro, loop overhead subtracted:

| Call | Mid core | Little core |
|---|---|---|
| stat, 2 levels | 7.7 us | 37 us |
| stat, 5 levels | 9.8 to 12 us | 52 us |
| stat, missing file | 10 us | 43 us |
| open, read, close | 22 us | 99 us |

- A path call costs about 10 times a native one. About 6 us is the trap itself; each directory level adds about 1 us. A lookup cache (N6) would save 2 to 4 us of 10: with 8,000 to 20,000 path calls in a Firefox start that is 0.03 to 0.08 s on mid cores. Dropped to low priority.
- The little cores are 5 times slower per call than the mid cores. Where a starting program runs matters more than the cache, which is the launch result above.

**Tile tap on a running app (N2). Confirmed, needs a decision.** With Firefox open, tapping its tile opens a second Firefox window in its own Android task (0.64 s) instead of bringing the first one forward. Changing that is a behaviour choice (some apps, like a terminal, are wanted several times).

### T5, 1.19.5 launch-boost: a launched program runs on the fast cores for its first 5 s

New module `launch_boost.rs`: when a launch's session id is known, every thread of the session is put on the faster cores (everything above the slowest class), and released 5 s later. `touch /usr/share/tawc/launch-boost.off` switches it off.

| Warm launch, same build | Window appears | First paint | Session restored |
|---|---|---|---|
| Boost on (4 runs) | 1,460 to 1,549 ms | 1,786 / 1,939 / 1,959 / 2,020 ms | 1,960 to 2,215 ms |
| Boost off (4 runs) | 1,600 to 1,743 ms | 2,147 / 2,253 / 2,365 / 2,454 ms | 2,379 to 2,772 ms |

- First paint about 0.38 s sooner on average (1.93 s against 2.31 s), session restore about 0.45 s sooner.
- Verdict: keep.

## Standing after six trial builds (2026-12-15)

Kept (all in the working tree, uncommitted; patches in `tmp/trials/`, APK `tmp/apk/tawc-v1.19.5-launch-boost-v8.apk`, installed on the tablet; whole tree as `tmp/trials/final-1.19.5-tree.patch` and `final-1.19.5-libhybris.patch`):

- T1 fence hand-off (libhybris + compositor).
- T2 queue instead of replace.
- T4 skip unchanged frames (kept for the halved frame count; battery verdict pending real power).
- T5 launch boost.
- The frame counters and trial switches (`frame-stats.start/stop`, `frame-queue.off`, `frame-skip.off`, `launch-boost.off`): to be removed or reduced before any release.

Not kept: T3 draw later.

Known gaps in the kept code, to settle before it is called done:

- The parked series also had a libhybris fix "attach only queued buffers" (a cancelled buffer could be shown, content jumping back) and held client buffers until TAWC's own GPU read finished. Neither is in the trial builds. No artefact was seen in screenshots, but stills cannot show this; needs eyes on the screen.
- Only Firefox was measured. GTK apps, the terminal, Xwayland and Vulkan clients (which keep waiting for their fence, as before) need a functional pass.
- The fence hand-off changes the `android_wlegl` protocol to version 3; TAWC_FORK.md and notes/rendering.md are not updated yet.


| Measure | 1.8.0 | 1.19.5 |
|---|---|---|
| Fling replay: new pictures shown, share of needed | 83% | 95 to 96% |
| Fling replay: hitches (a picture held two refreshes) per run | about 1,640 | about 260 |
| 720p60 video: frames TAWC draws per second | 120 | 60 to 72 |
| Warm Firefox launch to first paint | 2.1 to 2.2 s | 1.8 to 2.0 s |
| At rest | 0 frames | 0 frames |

Waiting on the user:

- Shader cache pref for Firefox (Z6, another 0.3 s at launch): ship it or not.
- Tile tap on a running app (N2): bring forward or new window.
- Keyboard at launch (N1): the soft keyboard opens whenever an app focuses a text field by itself, which resizes the window during launch. Wanted for a terminal, intrusive for a browser.
- Power readings with the tablet unplugged, to settle the battery effect of the new pipeline on video and to start the battery items (B0, B2, B3, B4, B5, B7).

Next trials not waiting on anything: S6 (lighter draw; needs a profileable build to see where TAWC's 2.5 to 6 ms of CPU per frame goes), S7 (touch timing), S5 (buffer age and damage for GTK apps), a functional pass over other apps.

## Round three: the user's decisions and other apps (2026-12-15)

The user's answers: shader cache yes; a tile tap on a running app brings its window forward, with "New window" first in the long-press menu; the keyboard waits for a tap. Power readings come next, when the tablet is unplugged (remind the user). Other apps to test: file manager, Chromium, Zen.

### T6, 1.19.6 tap-keyboard-window: the three decisions

- Shader cache: the Firefox install scripts write a defaults file (`apps/firefox/prefs.sh`, notes/firefox.md). Applied by hand to the tablet's existing Firefox with the same script; the default reads true after a restart.
- Tile tap: `RunningApp` + `EntryLauncher.launch(newWindow)` (notes/launcher.md "Tap on a running app"). On the tablet: tile tap with Firefox running brings it forward, still 1 window and 1 task; long-press shows New window first and it opens a second window in a second task; with two windows a tile tap brings one forward and opens nothing.
- Keyboard: `KeyboardGate` (notes/text-input.md "The keyboard waits for a tap"). On the tablet: no keyboard at launch for Firefox, Chromium, Files and Zen (1.19.0 raised it at launch for Chromium); a tap on Firefox's or Chromium's address bar raises it within 0.4 s; Back closes it and the next tap raises it again; a tap on empty page area lowers it; a drag does not raise it.

| Warm Firefox launch | Window appears | First paint | Session restored |
|---|---|---|---|
| 1.19.5 (boost) | 1,460 to 1,549 ms | 1,786 to 2,020 ms | 1,960 to 2,215 ms |
| 1.19.6 (boost, shader cache default, no keyboard resize) | 1,487 to 1,524 ms | 1,693 / 1,720 / 1,727 ms | 1,846 to 1,888 ms |

13 new unit tests (`RunningAppTest`, `KeyboardGateTest`) pass. Verdict: keep all three.

### Other apps on the new pipeline (1.19.0 = 1.8.0 pipeline against 1.19.6)

Same 42 recorded flings (103 s) on the Wikipedia article "Linux" for the browsers; the first 20 s of them on `/usr/bin` in list view for Files. Two runs each. Chromium and Zen Browser were installed on the tablet's distro for this (Install apps). Control went through a small perl listener in the guest (`tmp/cmp/ctl.pl`, `gsh.py`, `chan.sh`) instead of a running Firefox, because Firefox plus Chromium went over Android's limit of 32 child processes and Android killed the whole Linux session (see below).

| App | Measure | 1.8.0 pipeline | 1.19.6 |
|---|---|---|---|
| Zen Browser | new pictures on screen | 10,843 / 10,756 | 11,306 / 11,335 |
| Zen Browser | hitches (picture held 2 refreshes) | 440 / 442 | 97 / 82 |
| Zen Browser | held 3 or more refreshes | 62 / 66 | 22 / 18 |
| Zen Browser | finished frames never shown | 284 / 281 | 2 / 7 |
| Chromium | frames on screen | 3,357 / 3,243 | 3,261 / 3,339 |
| Chromium | on time, share | 37% / 35% | 35% / 37% |
| Files (20 s) | new pictures on screen | 787 / 847 | 797 / 858 |
| Files (20 s) | on the next refresh | 297 / 326 | 295 / 325 |

- Zen (Firefox engine) gains like Firefox: hitches down about 80%, lost frames gone.
- Chromium is unchanged and slow on both: about 32 frames per second, because its GPU process cannot start here and it draws in software (issues/chromium-gpu-process-gl-init-fails.md). The untested `--in-process-gpu` idea from that issue was tried: black window, no frames.
- Files is unchanged: Nautilus itself only produces about 40 frames per second. GTK 4 draws through libhybris's Vulkan platform, which still binds the buffer protocol at version 2, so the fence hand-off does not reach it. Candidate trial: the same hand-off in `vulkanplatform_wayland`.
- No regression seen in any of the three; screenshots of all three were read by a sub-agent: correct content, no black or stale areas.

Found on the way, none caused by the trial builds:

- Android's phantom process limit (32, global): Firefox and Chromium open together were enough; Android killed dbus and with it every Linux app. Documented in notes/session-service.md; the fix is the developer option "Disable child process restrictions" (or the adb commands there). Worth doing on this tablet; not done, it is an Android setting.
- Files segfaults during the full fling replay on both pipelines (fixed in round four: a NULL `android_wlegl` in libhybris's Vulkan platform; notes/rendering.md, "GTK 4 renderer").
- Files never asks for the soft keyboard (fixed in round four: the settings portal's missing `gtk-im-module`; notes/appearance.md).
- Zen's first window on a fresh profile did not fill the screen width (content ended at x = 2399 of 2560) during its welcome screens on 1.19.0; full width after them and on later launches. Seen once, not chased.

Next, in this order: power readings with the tablet unplugged (the user will say when; remind them), then the fence hand-off for Vulkan clients (GTK 4), S6, S7.

## Round four: Files (GTK 4) and the known issues (2026-12-15)

User request: deep dive into the file manager for optimizations, and fix the known issues. The tablet dropped off the network before this round started (the whole 192.168.0.x LAN answers "host unreachable" from here), so everything below was done without it and none of it is verified on the device yet.

### T7, 1.19.7 files-fixes

- **Soft keyboard in GTK 4 apps (fixed, verified off the tablet).** Cause: our own settings portal. With a portal present GTK 4 fills every `org.gnome.desktop.interface` key the portal leaves out from its built-in table, where `gtk-im-module` is "simple", an input method that never talks to the compositor. The portal now serves `gtk-im-module` "". Reproduced in a container with the tablet's Debian packages (`tmp/gtkrepro/`): no portal: Files binds text input at startup; portal with our keys: never; portal with the fix: binds again. This has been broken for every GTK 4 app since 1.6.0.
- **Files crash while scrolling (workaround, replaced in 1.19.8, see below).** `GSK_RENDERER=gl` on Mali is back (it was in 1.10.0, lost in the restart from 1.8.0). 
- Unit tests: `RootfsEnvTest`, `NotificationServerTest` pass.

### Files on the tablet: results (1.19.7 and 1.19.8, same day)

Replay: the recorded flings over `/usr/bin` in list view, 20 s (`tmp/touch/user1-20s.txt`) and the full 103 s. "New frames" are TAWC frames that carried a new app frame, from the frame stats file.

| Build, renderer | New frames in 20 s | On screen after 1 / 2 / 3+ refreshes | Full replay, 3 runs |
|---|---|---|---|
| 1.19.7, GL (`GSK_RENDERER=gl`) | 637, 679 | 1 / 302 / 284 and 0 / 291 / 344 | survived 3 of 3 (2,375 / 2,094 / 2,399 frames) |
| 1.19.7, Vulkan (GTK's default) | 792 | 289 / 182 / 279 | crashed 2 of 2 (3 of 3 on older builds) |
| 1.19.8, Vulkan, bind loop fixed, fence handed to TAWC | 799, 875 | 290 / 181 / 284 and 328 / 228 / 276 | survived 3 of 3 (2,601 / 2,615 / 2,610 frames) |
| 1.19.8, Vulkan, bind loop fixed, fence waited in the app (`HYBRIS_VK_NO_FENCE=1`) | 804, 843 | 289 / 177 / 291 and 338 / 142 / 315 | not run |

What the numbers say:

- **The crash was ours.** gdb on the tablet: SIGSEGV at address 0x18 in `wl_proxy_create_wrapper(NULL)`, called from `WaylandNativeWindowBuffer::wlbuffer_from_native_handle` in libhybris's Vulkan platform. The window's `android_wlegl` was NULL because the wait for the bind stopped at the first dispatch that handled any event (`while (ret == 0 && !wlegl)`). GTK makes a Vulkan surface per popup and Files shows a popup while scrolling, so a busy main thread eventually hit it. Fixed in both libhybris platforms (the EGL one has the same loop). Kept.
- **GL is the slower renderer here**, so `GSK_RENDERER=gl` on Mali (1.19.7) is dropped again. Per frame, from a `WAYLAND_DEBUG` trace: frame callback to commit p50 17.8 ms on GL against 10.7 ms on Vulkan; main thread 72 to 85% of a core on GL against 59% on Vulkan; GL never makes the next refresh.
- **Fence hand-off from the Vulkan platform: no gain, dropped.** Same frame counts with the wait in the app or in TAWC. The Vulkan platform waits for its own frame callback before it presents, and by then the GPU is normally done.
- **Files is limited by its own main thread, at a clock Android holds down.** Profile of the main thread during the full replay (gdb samples): about 40% idle in `ppoll`, the rest in GTK (`gtk_widget_measure`, `gtk_css_node_*`, `gtk_css_selector_tree_match`), GObject and GLib: list rows being recycled, measured and restyled, not drawing. During flings all three clusters sit at the touch-boost floor (1.07 / 1.16 / 1.11 GHz) for 92 to 96% of the time; a plain busy loop does get 2.6 GHz. Upper bound, with a helper loop forcing the mid cluster to 2.6 GHz: frame work drops to p50 8.8 ms, but new frames only go from about 660 to about 750 in 20 s on GL, because a frame that misses a refresh waits for the next frame callback.
- **No lever for the clock without root.** `sched_setattr` with `uclamp.min` 1024 is accepted for the app's threads but does not move the frequency on this kernel (it only keeps the thread off the little cores: 706 / 693 frames, no gain); `dumpsys performance_hint` reports `HAL Support: false`; the schedtune cgroups need root. A permanent helper loop is not acceptable (a core at full power for nothing).

Conclusion for Files: nothing left in TAWC's part of the frame worth a trial. What remains is inside GTK 4.24 / Nautilus 51 (list view cost per row), outside this project, or a per-app choice the user could make (icon view shows fewer, bigger rows per screen).

Other fixes verified on the tablet:

- **Keyboard in GTK 4 apps** (portal serves `gtk-im-module`): Files binds `zwp_text_input_manager_v3`, a tap on the path bar raises the keyboard, a key tap arrives as `commit_string("f")`, Back hides it. No keyboard at launch.
- **Black, frozen window on a cold start** (found this round, present since 1.8.0): after the compositor idles out and its service is destroyed, a new `CompositorActivity`'s surface could register before `nativeStartCompositor` ran; the event was dropped and the window never got a size. `CompositorActivity` now holds the surface back until the compositor runs. Six cold launches of Files on 1.19.8: start before register every time, window live at 2560x1414.
- **Android's phantom process limit**: `settings put global settings_enable_monitor_phantom_procs false` set over adb. Chromium + Firefox + Zen open together (73 to 75 Linux processes, the limit is 32) stayed alive for more than 100 s; two browsers used to get the whole session killed. It is a device setting, not part of the APK: it survives reboots but has to be set again after a factory reset, and on any other device.

### Resize freeze on Vulkan (found and fixed at the end of the round)

- With the keyboard fix in, a tap on Files' path bar opened the keyboard and froze Files for good (1.19.8, with or without the fence hand-off): no commit after the resize configure. Cause: libhybris ignored the window disconnect Android's Vulkan sends before it rebuilds a swapchain (notes/rendering.md, "GTK 4 renderer").
- 1.19.9 files-vulkan-resize (final build of the round: bind loops, disconnect handling, cold-start fix, keyboard fix; no Vulkan fence hand-off, no `GSK_RENDERER`): keyboard opened and closed three times, Files drew 14 / 10 / 7 frames after each shrink and redrew after each grow; screenshots show a full-width 1:1 window above the keyboard and full height after it; context menu drawn.
- Same build, replays: full 103 s twice, no crash (2,547 / 2,536 new frames); 20 s twice: 804 / 842 new frames, 286 / 206 / 269 and 335 / 183 / 278 after 1 / 2 / 3+ refreshes. Same as 1.19.8.
- The libhybris changes (EGL fence hand-off, bind loops, disconnect handling) are committed in `deps/libhybris` as three commits under the `TAWC_FORK.md` commit, tag `tawc-15-Dec-2026-0`, pin bumped in `deps/deps.list`. Not pushed: `origin` is the upstream author's repository. A bundle of the four commits is at `tmp/libhybris-tawc-15-Dec-2026-0.bundle`.

### Other known issues

- Chromium in software: unchanged. The route is plans/libhybris-surfaceless.md, whose first step is a trace on a device; even done, it gives GPU rasterization but not GPU compositing.

## Power readings, tablet unplugged (2026-12-15)

Method: `tmp/cmp/pw.sh` (a loop on the tablet logs the battery's `current_now` and `voltage_now` every second), `tmp/cmp/pwrun.sh` per build, `tmp/cmp/pwall.sh` for the sequence. Brightness fixed at 91 of 255 (manual), Wi-Fi on (adb), battery 100% to 95%, 26 to 30 C. Each figure is the mean over the segment without its first 5 s; "sd" is the spread of the one-second samples. Order: new pipeline (1.19.9), old pipeline (1.19.0 = 1.8.0 pipeline with counters), new again. Raw data: `tmp/cmp/pw-power-2026-12-15.log`, `tmp/cmp/pw-marks-2026-12-15.txt`, report `tmp/cmp/pw-report-2026-12-15.txt`.

| Case (Firefox unless noted) | 1.19.9, first | 1.19.0 (old) | 1.19.9, second | sd |
|---|---|---|---|---|
| Still page (YouTube results), 75 s | 1,910 mW | 2,014 mW | 1,860 mW | about 200 |
| Fling replay, 98 s | 5,256 mW | 5,203 mW | 5,405 mW | 290 to 650 |
| 720p VP9 video, 90 s | 2,953 mW | 3,022 mW | 3,046 mW | 110 to 190 |
| Video frames dropped in those 90 s | 2 of 5,420 | 54 of 5,423 | 6 of 5,414 | |

| Other readings (1.19.9) | mW |
|---|---|
| Android home screen, 120 Hz (three readings) | 1,454 / 1,475 / 1,559 |
| Android home screen, 60 Hz (two readings) | 1,142 / 1,130 |
| Firefox, paused video page, 120 Hz | 1,834 |
| Firefox, paused video page, 60 Hz | 1,449 |
| Firefox open but Android home in front | 1,452 |
| Screen off, Linux session and Firefox alive | 122 (noisy: sd 185, 51 samples) |

What they say:

- **The new pipeline costs no measurable extra power.** Flings: 5,330 mW mean against 5,203 (+2.4%, inside the run-to-run spread of 150 mW between the two new runs) for about 15% more frames shown. Video: 3,000 against 3,022 mW, with fewer dropped frames. Still page: 1,885 against 2,014 mW. The energy model's "+20% on video" was wrong; its voltage curve overstated the cost of the little cores running faster. T1, T2 and T4 stay.
- **120 Hz costs about 330 to 390 mW whatever is on screen.** Home screen: about 1,495 mW at 120 Hz against 1,136 mW at 60 Hz. Still Firefox page: 1,834 against 1,449 mW. The tablet's own setting is fixed 120 Hz (`min_refresh_rate` 120), so this is the user's choice, not TAWC's; B1 (let the rate follow content) could only save it if TAWC asked for 60 Hz itself on still content, and the estimate in the table (150 to 350 mW) was about right.
- **A still Firefox page in front costs about 310 to 400 mW more than Android's home screen** at the same refresh rate (1,834 to 1,910 against about 1,495 at 120 Hz; 1,449 against 1,136 at 60 Hz), and nothing once Android's home is in front (1,452). Nothing on screen changes in that state, so this is the best battery lead found so far. Not yet attributed: candidates are TAWC's vsync tick and frame callbacks still running at the panel rate, Firefox waking for them, and SurfaceFlinger composing the extra layer.
- **Screen off is cheap:** about 0.1 W with the session alive.
- For scale: fling-scrolling Firefox draws 5.3 W, 3.5 times the still page; video 3.0 W.

## Queue after the battery readings (user decisions, 2026-12-15)

The user judged 1.19.9 stable on 2026-12-15: the working tree is committed on `phone` (ad77204e) and the queue is started.

First, before the numbered items: merge upstream main, with a before/after comparison of performance (user: "do a before and after comparison to see how/if it affects performance. so we know where we're at."). The merge is on branch `phone-upstream-merge`, and since the interleaved rerun of 2026-12-16 `phone` points at it too (old tip ad77204e). See "Upstream merge" below.

Fix attempts, in this order:

1. Firefox stalls at the splash when ZeroTier has to connect first (issues/firefox-splash-stall-with-zerotier.md). Parked on 2026-12-16 (user: "later"): it needs a ZeroTier network linked on the tablet's distro, or three facts from the phone (the splash log after 20 s, whether Remote access answers during the stall, whether "Start fullscreen" is on).
2. Split-screen and pop-up windows freeze when not focused (issues/multi-window-unfocused-host-not-live.md). Fixed in build 1.20.3 on 2026-12-16 (commit c4d04a5f): on the tablet the unfocused half went from 0 to 603 frames in 10 s, the first tap on it is no longer lost, and a single fullscreen window measures the same as before. Measured on the S23 on 2026-12-18, pop-up view included: the unfocused window keeps drawing (notes/multi-activity.md); issue file deleted.
3. Chromium draws in software (issues/chromium-gpu-process-gl-init-fails.md, plans/libhybris-surfaceless.md). Tried on 2026-12-16 with `--in-process-gpu`: it scrolls at 98% on-time instead of 34%, but Chromium then burns CPU at idle and when hidden, so it is not kept; see "Queue item 3" at the end.

Further investigation, after those:

4. Files scrolls slowly: look for a lever on the GTK or Android side through TAWC (issues/files-gtk4-list-scrolling-slow.md). Done on 2026-12-16: a frame callback sent early to a client that is behind gives Files 27% more frames at the same CPU (build 1.21.0, commit 2c66f9e8); nothing else found on TAWC's side. See "Queue item 4" at the end.

5. A still Firefox page in front costs 310 to 400 mW more than Android's home at the same refresh rate ("Power readings" above); find what draws it. Done 2026-12-16: not a TAWC cost. A still page causes no drawing and no CPU load, and on battery the same engine as a native Android app (Klar) costs the same within the spread (+26 mW static, +47 mW YouTube results); Android's home is just the cheapest screen. Three idle wakeup sources in the app were found and removed on the way (1.21.2, commit f9b6b574). See "Queue item 5" at the end.

Postponed, kept as issues: issues/keyboard-up-window-fractional-stretch.md, issues/zen-first-window-not-full-width.md.

Upstream check (origin/main fetched 2026-12-15, at 30462e69 from 2026-12-07, 25 commits ahead of the base of `phone`): upstream has fixed two of the three tawcroot gaps listed in our `issues/` (signals against blocking calls, and `/dev/shm` names, now held by a new IPC broker that also adds SysV IPC); the exec-through-a-`/proc/self/exe`-symlink issue is still open there. Taking it means merging upstream main into `phone`; the user approved that the same day.


## Upstream merge: before and after (2026-12-15)

Upstream main (30462e69: blocking calls wait in guest context, IPC broker with SysV IPC and shared `/dev/shm` names) is merged on branch `phone-upstream-merge` (79e1bffd), built as 1.20.0 `upstream-merge`. `phone` stays at 1.19.9 (ad77204e) until the user decides. Merge choices are in the commit message; the one that differs from upstream is that `accept` and `accept4` stay trapped on every arch for the ZeroTier net policy (handed off, the post phase drops refused sockets).

Tests: tawcroot host suite 1,180 of 1,180 (in the Docker image, with `--ulimit nofile=65536:524288`), device suite on the tablet 1,072 of 1,072. On the tablet with 1.20.0: a signal interrupts a blocking `accept` and a blocking pipe read, loopback and unix accept, a `/dev/shm` name seen by another process, SysV shm, outbound TCP, the webcam (QUERYCAP from perl, 3 s of 640x480 capture in Firefox), audio (an AudioTrack of the app active during a tone), a notification over the session bus (gdbus; this distro has no libnotify, so Firefox's own go to its popup), Files with the keyboard up and down (two screenshots PASS). Not exercised on the tablet: the ZeroTier policy with a real tunnel.

Same tablet, same evening, plugged in; tools `tmp/cmp/mergecmp.sh`, `tcost.sh`, logs `tmp/cmp/mergecmp-before.log`, `mergecmp-after.log`, `tcost-before.log`:

| Measure | 1.19.9 | 1.20.0 merged |
|---|---|---|
| Firefox cold launch, tap to first paint (ms) | 1609, 1709, 1782, 1716, 1691 (median 1709) | 1624, 1837, 1760, 1784, 1705, 1712, 1751 (median 1751) |
| Firefox warm launch (ms) | 1624, 1653, 1538 | 1697, 1716 |
| Firefox fling replay (fps) | 112.8, 114.2 | 113.4, 114.5 |
| Files 20 s replay, new frames | 800, 841 | 821, 847 |
| 720p video 45 s from the same position, Linux side (% of a core) | 266, 260, 274, 278 | 286, 280, 277 |
| Same, TAWC process (% of a core) | 57.0, 53.9, 55.7, 56.6 | 58.9, 58.4, 59.0 |
| `stat` of a file (µs) | 6.2 to 7.5 | 6.1 to 7.3 |
| open + read + close (µs) | 19.8 to 20.4 | 17.4 to 17.7 |
| 200 x `/bin/true` (ms) | 590 to 697 | 551 to 661 |
| 50 x `perl -e 1` (ms) | 240 to 294 | 278 to 293 |
| 300 x `echo x \| cat` (s) | 1.80 to 1.98 | 1.76 to 1.79 |

Reading: flings, Files, file calls, process starts and pipes are equal or better (open + read + close about 12% faster, from upstream's narrower `fcntl` trap). Launch (about 40 ms cold, perhaps 100 ms warm) and video CPU (about 4%) look a little worse but sit at the edge of the spread: the same build gives 260 to 278 on video, and the runs were not interleaved (TAWC's own process, which tawcroot does not touch, also reads 3 points higher, which points at the tablet's state rather than the merge). The handler sets differ only by fork-like `clone`, SysV IPC, the masked waits with a non-NULL mask and fewer `fcntl` traps; blocking socket sends and accepts take the longer handoff path (two traps). Open: an interleaved run (`tmp/cmp/ab.sh ROUNDS`: per leg install, two warm launches, socket costs with `sockbench.sh`, one video sample, battery temperature) to settle launch and video.

### Interleaved rerun (2026-12-16)

`tmp/cmp/ab.sh 3` (log `tmp/cmp/ab.log`): 1.19.9 and 1.20.0 installed in turn, three rounds, each leg two warm launches, the socket benchmark and one 45 s video sample. Battery temperature rose from 24.3 to 26.9 °C across the run, the same for both builds. A first attempt was spoiled by the screen timeout (`tmp/cmp/ab-spoiled.log`); unattended runs need `screen_off_timeout` raised first.

| Measure | 1.19.9 | 1.20.0 merged |
|---|---|---|
| Firefox warm launch to first paint (ms, 6 each) | 1583 to 1772, median 1679 | 1597 to 1805, median 1675 |
| 720p video, Linux side (% of a core) | 279, 291, 274 | 277, 277, 279 |
| Same, TAWC process (% of a core) | 56.8, 62.1, 57.6 | 57.9, 56.9, 58.2 |
| Blocking `send` on a socket pair (µs, 9 each) | 13.5 to 17.8, median 16.2 | 19.3 to 30.3, median 24.9 |
| `MSG_DONTWAIT` `send` (µs) | 15.6 to 23.1, median 16.8 | 16.9 to 23.9, median 18.3 |
| TCP loopback connect + accept + close pair (µs) | 241 to 283, median 256 | 245 to 280, median 258 |

Reading: the launch and video differences of the first comparison were noise; interleaved, the two builds are equal. The one real cost is a blocking socket send, about 8 µs (50%) slower per call: it now takes upstream's two-trap handoff so that a signal can interrupt it. Non-blocking sends and accepts are unchanged, and the video run, which is socket-heavy, shows no difference, so nothing a user would notice. The merge is settled as performance-neutral.

## Queue item 3: Chromium on the GPU (2026-12-16). Works, not kept.

Full write-up and the parked libhybris patch: issues/chromium-gpu-process-gl-init-fails.md ("Option 2"), issues/chromium-in-process-gpu-libhybris.patch.

- Assumption: Chromium can draw through the GPU if GL runs in the browser process (`--in-process-gpu`). Confirmed, after four libhybris changes (platform extension strings, three functions missing from the `eglGetProcAddress` table, the GBM platform name Chromium always uses, frame timing from `wp_presentation`).
- Gain on the 42 flings: 3,569 frames with 34% on the next refresh in software; 6,336 to 6,525 frames with 98% on the next refresh on the GPU, at the same CPU (92 to 95% of a core against 89%).
- Cost that sinks it: Chromium's compositor redraws every hidden helper window 60 times a second on this path (21% of a core on a static page against 4 to 5%, 52% after a scrolling session), and a hidden window with an animation runs flat out (171% of a core against 7%). Both are in Chromium's code for this path, with no switch. Not kept; nothing of it is in the launcher or the fork.
- Kept: a libhybris crash fix found on the way (a window destroyed right after its first use of a new buffer could abort the app: `Assertion 'it != fronted.end()' failed`). Committed in the fork (tag `tawc-16-Dec-2026-0`, pin bumped in 22d7143f).

## Queue item 4: Files scrolling (2026-12-16). Early frame callback for a late client: kept as trial 1.21.0.

Issue: issues/files-gtk4-list-scrolling-slow.md. Code: `compositor/src/late_callback.rs` (notes/rendering.md, "Frame clock"). Build `tmp/apk/tawc-v1.21.0-late-callback-v8.apk` (1.20.4 plus this), commit 2c66f9e8. Switch for comparisons: `touch /usr/share/tawc/late-callback.off` in the guest.

- Assumption (left open in round four): Files' frame takes about 10 ms, misses the refresh by 1 to 2 ms, and then waits for the next tick's frame callback before it may start the next frame, so it settles on every second refresh. Sending the callback at once when a window's commit asks for one more than a refresh after its last callback removes that wait. Confirmed.
- Napkin math: 10 ms of work plus 6 ms of waiting is 16 ms per frame; without the wait about 10 ms, so up to 60% more frames while a fling runs, less over a replay with pauses and heavy frames.
- Files, 20 s fling replay over `/usr/bin`, same build, switch flipped between runs, three pairs: 806 / 862 / 869 frames off, 1,048 / 1,122 / 1,054 on (+27%). Frames on screen the refresh after the previous one: 308 / 362 / 338 off, 585 / 668 / 608 on. Files' main thread: 44.2 / 45.3 / 41.9% of a core off, 47.5 / 43.3 / 45.7% on. TAWC's render thread 8.4% against 10.2%. CPU clocks unchanged (1.10 / 1.03 / 1.07 GHz means).
- Per frame, from a `WAYLAND_DEBUG` trace of Files (two runs each): commit to next callback p50 5.8 ms off, 0.6 to 0.8 ms on (mean 6.0 against 2.4); commit to commit p50 16.2 ms off, 10.3 to 11.0 ms on. Callback to commit (Files' own work) is the same in both: p50 about 10 ms, p90 24 to 28 ms, with about a quarter of the frames over 16.7 ms.
- Firefox, 42 flings on the Wikipedia article, two pairs: 11,347 / 11,126 frames off, 10,979 / 11,209 on; the early callback fired 0 times. Unaffected.
- Chromium (software), same flings, two pairs: 3,567 / 3,867 off, 3,680 / 3,715 on; fired about 2,700 times per run, same CPU. Neutral: its limit is its own software drawing.
- GTK side, one cheap check: `GTK_A11Y=none` for Files, three pairs: 978 / 1,019 / 999 plain, 1,060 / 996 / 1,033 without. Inside the spread; the guest has no AT-SPI installed and already sets `NO_AT_BRIDGE=1`. Not kept.
- Not retried: the CPU clock (round four: no unprivileged lever on this tablet). It still sits at the touch-boost floor with the early callback on.

Reading: the part of a Files frame that was TAWC's (the wait for the tick) is gone. The rest is GTK 4 / Nautilus measuring and restyling recycled rows on a core held at 1.1 GHz, outside this project.

## Queue item 5: the still page (2026-12-16). Not a TAWC cost: a native Android browser costs the same. Idle wakeups removed on the way (1.21.2).

Scripts: `tmp/cmp/still.sh` (SurfaceFlinger frames, TAWC ticks, CPU by thread system wide), `tmp/cmp/wakes.sh` (wakeups and CPU per thread of the app and every guest process), `tmp/cmp/pwstill.sh` and `tmp/cmp/pwctl.sh` (the unplugged power runs), `tmp/cmp/pwidle.sh` (idle power, 1.21.0 against 1.21.2). Build `tmp/apk/tawc-v1.21.2-idle-wakeups-v8.apk` (1.21.0 plus the three fixes below), commit f9b6b574.

- Assumption from the power readings: with a still page in front something keeps running (TAWC's vsync tick and frame callbacks, Firefox waking for them, SurfaceFlinger composing). Refuted. 30 s with nothing touched, tablet on its charger: a static page in Firefox gives 0 TAWC ticks, 0 frames drawn, 1 SurfaceFlinger frame, and 12.8% of one core for the whole system; Android's home in front gives 1 frame and 11.9%. The YouTube results page used for the power reading gives 156 ticks in 35 s (all skipped as unchanged), 2 SurfaceFlinger frames and 25.7%, the extra being the page's own scripts (Firefox content process 9.1%, timer thread 2.1%).
- Napkin math: 14% of one core at 1.1 GHz is some tens of mW, not 310 to 400. And the old readings show the same gap at 60 Hz (313 mW) as at 120 Hz (339 mW), which fits something that does not scale with frames.
- What is left: what the screen shows (web page against the dark home screen; panel type not confirmed from the device), the order and temperature of the old readings (home and still page were not interleaved), or a fixed cost of TAWC's window being in front. `tmp/cmp/pwstill.sh` interleaves Android home, TAWC's own home screen, a white page, a black page and the YouTube results page at fixed brightness; it needs the tablet unplugged.
- A power reading on the charger does not work: `usb/current_now_port1` times `voltage_now_port1` looked plausible (1.6 to 1.9 W) but did not move between brightness 20 and 230, so its numbers were thrown away.
- Found on the way, version-independent: TAWC's own process woke 110 times a second and used 4.0% of a core with everything idle and Android's home in front, for as long as a Linux session was alive. Sources (scheduler trace with `atrace sched`, stack with `simpleperf` on a build made profileable for the purpose): a metrics-file thread inside the ZeroTier core that polls every 10 ms from library load (93 wakeups a second, 1.1%), the two audio bridge threads polling every 200 ms to see a stop flag (5 a second and 0.4 to 0.5% each), and the session bus thread walking `/proc` every 10 s (1.1%).
- Fixes: a thread-free stand-in for the core's `save_to_file.h` (`zerotier/src/stubs/`), an untimed poll with a wake pipe in `AudioBridge`, the bus idle check every 60 s instead of 10. Measured with `tmp/cmp/wakes.sh` (its rates run about 1.7 times high because its two snapshots are slow; same scale before and after): app 195 wakeups a second and 7.1% of a core before, 8 and 1.1% after; what is left is the compositor's 250 ms housekeeping timer. Checked on the tablet: the ZeroTier node test passes in the build container; a silent clip plays twice with the output thread asleep in between, a 3 s recording starts and stops the input thread, and quitting Firefox ends both threads within 10 s and a relaunch brings them back.
- Unplugged run 1 (2026-12-16, `tmp/cmp/pwstill.sh`, build 1.21.2, brightness 91, 60 s per screen, three interleaved rounds, a Linux session with Firefox alive throughout), mW:

| Screen in front | Round 1 | Round 2 | Round 3 | Mean over Android home |
|---|---|---|---|---|
| Android home | 1,633 | 1,431 | 1,421 | |
| TAWC's own home screen | 1,704 | 1,512 | 1,548 | +93 |
| Firefox, white page | 1,784 | 1,607 | 1,620 | +175 |
| Firefox, black page | 1,685 | 1,660 | 1,717 | +192 |
| Firefox, YouTube results | 1,859 | 1,944 | 1,783 | +367 |

- Reading of run 1: the gap is real and reproduces interleaved (the YouTube results page is the old 310 to 400 mW reading). It is not screen content: white and black cost the same at this brightness. It comes in three steps: TAWC's own Android screen over the launcher (+93), a Linux window with a still page over that (about +80), the YouTube page's own scripts over a static page (about +190). Round 1 started right after unplugging at 100% and is noisier (sd up to 330 mW per sample against about 120 later). SurfaceFlinger runs the panel at 120 Hz in both cases and composes every layer on the display hardware in both; the one difference in its layer list is the wallpaper, which the launcher case composes by GPU.
- Assumption after run 1: the gap is TAWC's. Control run (`tmp/cmp/pwctl.sh`, same conditions, three interleaved rounds): an ordinary Android app (Settings) and the Android Firefox already on the tablet (Klar, same engine) on the same two URLs (`https://example.org/` as the static page; Klar gets YouTube's mobile layout, Firefox in TAWC the desktop one), mW:

| Screen in front | Round 1 | Round 2 | Round 3 | Mean over Android home |
|---|---|---|---|---|
| Android home | 1,550 | 1,488 | 1,493 | |
| Android Settings | 1,718 | 1,714 | 1,701 | +201 |
| TAWC's own home screen | 1,620 | 1,593 | 1,592 | +91 |
| Klar (Android), static page | 1,674 | 1,637 | 1,611 | +130 |
| Firefox in TAWC, static page | 1,657 | 1,629 | 1,714 | +156 |
| Klar (Android), YouTube results | 1,847 | 1,763 | 1,787 | +289 |
| Firefox in TAWC, YouTube results | 1,825 | 1,849 | 1,863 | +335 |

- Result: refuted. Android's home screen is simply the cheapest screen on this tablet; every app costs 90 to 200 mW more, and the YouTube results page costs about 300 mW more in a native Android browser too. Firefox in TAWC against the same engine as an Android app: +26 mW on a static page and +47 mW on the YouTube page, both inside the spread between rounds (up to 85 mW for the same screen). The 310 to 400 mW was a comparison against the wrong baseline, not a cost of TAWC. Nothing to fix; item 5 closed.
- Expected gain: small while the screen is on (a few tens of mW at most out of 1.5 W). Measured unplugged (`tmp/cmp/pwidle.sh`: 1.21.0 against 1.21.2 installed in turn, order A B B A, Firefox alive on a blank page): Android home in front, 120 s each: 1,465 and 1,521 mW before, 1,471 and 1,498 after. Screen off, 180 s each: 99 and 97 mW before, 105 and 122 after (noisy: the tablet sleeps for part of the time and the sampler with it). No power gain that this method can show in either case; what the fixes remove is the 6% of a core, which is below the spread of the readings (about 50 mW). Kept as tidiness, not as a battery win.
