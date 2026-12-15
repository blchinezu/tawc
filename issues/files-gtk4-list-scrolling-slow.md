# Files (GTK 4 list view) scrolls at about 40 frames per second on a 120 Hz tablet

Lenovo Tab P11 Pro Gen 2 (Mali-G77, Android 14), nautilus 51, GTK 4.24, trial build 1.19.9. Fling replay over `/usr/bin` in list view: about 40 new frames per second; a third of the frames make the next refresh, a third take three or more.

Measured (plans/performance.md, round four): the limit is Files' own main thread, in GTK's row measuring and CSS restyling as list rows are recycled, not in drawing and not in TAWC. Android keeps every CPU cluster near 1.1 GHz during the flings although 2.6 GHz is available. Forcing 2.6 GHz with a helper load gave about 10% more frames. No unprivileged way to raise the clock was found: `uclamp.min` through `sched_setattr` is accepted but ignored by this kernel's governor, the ADPF hint HAL is unsupported, schedtune needs root.

Ideas not tried yet, for the later investigation the user queued on 2026-12-15:

- Android side: whether TAWC's own process can get the boost for its children (ADPF `PerformanceHintManager` sessions with the guest thread ids, `setFrameRate`/game mode hints, a sustained-performance or `THREAD_PRIORITY` route), and whether the touch boost can be extended while a fling's frames keep coming.
- GTK side through TAWC: settings or environment that cut per-row cost (the GTK CSS theme TAWC ships or selects, `GTK_DEBUG`/`GSK` flags, font and icon settings served by the settings portal, list view against grid view defaults).
- Frame pacing: a frame that misses a refresh waits for the next frame callback; whether sending the callback earlier for a late client recovers the lost refresh.
