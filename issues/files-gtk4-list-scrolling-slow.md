# Files (GTK 4 list view) scrolls at about 40 frames per second on a 120 Hz tablet

Lenovo Tab P11 Pro Gen 2 (Mali-G77, Android 14), nautilus 51, GTK 4.24, trial build 1.19.9. Fling replay over `/usr/bin` in list view: about 40 new frames per second; a third of the frames make the next refresh, a third take three or more.

Measured (plans/performance.md, round four): the limit is Files' own main thread, in GTK's row measuring and CSS restyling as list rows are recycled, not in drawing and not in TAWC. Android keeps every CPU cluster near 1.1 GHz during the flings although 2.6 GHz is available. Forcing 2.6 GHz with a helper load gave about 10% more frames. No unprivileged way to raise the clock was found: `uclamp.min` through `sched_setattr` is accepted but ignored by this kernel's governor, the ADPF hint HAL is unsupported, schedtune needs root.

Ideas not tried yet, for the later investigation the user queued on 2026-12-15:

- Android side: whether TAWC's own process can get the boost for its children (ADPF `PerformanceHintManager` sessions with the guest thread ids, `setFrameRate`/game mode hints, a sustained-performance or `THREAD_PRIORITY` route), and whether the touch boost can be extended while a fling's frames keep coming.
- GTK side through TAWC: settings or environment that cut per-row cost (the GTK CSS theme TAWC ships or selects, `GTK_DEBUG`/`GSK` flags, font and icon settings served by the settings portal, list view against grid view defaults).
- Frame pacing: a frame that misses a refresh waits for the next frame callback; whether sending the callback earlier for a late client recovers the lost refresh. Tried on 2026-12-16 and it does: see below.

## 2026-12-16: early frame callback (trial build 1.21.0, uncommitted)

`compositor/src/late_callback.rs` sends a window's frame callback at once when its commit asks for one more than a refresh after the last one went out. Files on the tablet, 20 s fling replay, switch flipped between runs: 806 / 862 / 869 frames without, 1,048 / 1,122 / 1,054 with (+27%), same CPU. The wait between a commit and the next callback went from 5.8 ms to under 1 ms (median), frame spacing from 16.2 ms to about 10.5 ms. Firefox and Chromium are unaffected. Numbers: plans/performance.md, "Queue item 4".

What is left is Files' own work per frame: about 10 ms for a typical frame and over 16.7 ms for a quarter of them (GTK measuring and restyling recycled rows), on cores Android holds at 1.1 GHz. `GTK_A11Y=none` made no difference. Still untried on the GTK side: the theme and settings-portal keys, GSK flags. No further lever is known on TAWC's side, so this issue can be closed once the early callback is committed, unless the remaining gap is worth a GTK-side round.
