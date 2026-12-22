# Easy Effects crashed when its Input page opened (probably upstream's, not reproduced since)

Seen 2026-12-22 on the tablet (1.47.3, `Test`, Debian sid, Easy Effects 8.3.3, Qt 6.11.2, `QT_QUICK_BACKEND=software`, Noise Reduction and Compressor loaded): exit code 139 within seconds of opening Input. Six crashes between 20:32 and 20:36 (one from the tile, five of six scripted starts), then none in about 130 starts with the same quick page changes and 48 times hiding and showing its window. No backtrace of ours.

Upstream has the same kind of crash open, without a fix that its reporters confirm: wwmm/easyeffects#5120 (segfault when changing tabs, gone without Noise Reduction for one reporter) and #5456 (8.3.2, segfault as the window opens with Output or Input as the saved page and effects loaded). Their backtraces end in `QV4::QmlListWrapper::toVariant`, Qt's QML engine reading a list that is gone. Whether ours is the same is a guess from the symptoms.

Effect on the user: TAWC shows its error screen and the tile starts it again. A recording in progress goes on with the plain Android microphone without a gap (checked on the tablet with a forced crash).

Checked and not the cause: its saved settings (page, preset, none at all), empty caches, a leftover lock after a hard kill, libc 2.43 against 2.44, gdb's packages, CPU load, a fresh start of TAWC, an app update while it ran, loud or silent input, `QV4_GC_TIMELIMIT=1` and `QV4_MM_AGGRESSIVE_GC=1`.

If it comes back: preload a `SIGSEGV` handler that writes `backtrace()` and `/proc/self/maps`, and compare with upstream's frames.
