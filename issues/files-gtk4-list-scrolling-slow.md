# Files (GTK 4) doesn't scroll at 120 Hz while new rows come in

Lenovo Tab P11 Pro Gen 2 (Mali-G77, Android 14), nautilus 51, GTK 4.24. The two largest costs are gone: the shadow under every icon (1.52.0) and GTK filling cells again that it already had (the module in [../notes/gtk4-lists.md](../notes/gtk4-lists.md)). In a folder of 5000 files, scrolled so that only new rows come in, the icon view now makes about 70 pictures per second (was 17) and the list view 74 to 80 (was 45 to 56). Numbers and method: [../notes/performance.md](../notes/performance.md) "Files (GTK 4)".

What is left per picture on the main thread, about 9 ms: updates 2.6 to 3.5, layout 2 to 2.7, drawing 3.7.

Helps a little: mimalloc, measured before the module, not built in ([../notes/performance.md](../notes/performance.md) "Second round of 2026-12-25"). Doesn't help: `GTK_A11Y=none`, `GSK_RENDERER=gl`, software drawing. Android keeps every CPU cluster near 1.1 GHz during flings although 2.6 GHz is available; forcing 2.6 GHz with a helper load gave about 10% more frames. No unprivileged way to raise the clock was found: `uclamp.min` through `sched_setattr` is accepted but ignored by this kernel's governor, the ADPF hint HAL is unsupported, schedtune needs root.
