# Unfocused split-screen windows don't update

Reported on Galaxy S23 Ultra (One UI 8.5, Android 16) with Debian's Firefox, 2026-12-06: in split screen or pop-up view, a TAWC window that is visible but not focused stayed frozen until tapped.

Fixed in trial build 1.20.3 (2026-12-16), waiting for confirmation on the phone, in particular in pop-up view, which the tablet test did not cover. Delete this file once confirmed. Design: notes/multi-activity.md ("Focus, visibility and suspend").

Measured on the Lenovo Tab P11 Pro Gen 2 (split screen set up with `dumpsys activity service SystemUIService WMShell splitscreen moveToSideStage <taskId> 1`, Firefox playing a 60 fps video in one half):

- Unfocused half, Android Settings focused: 0 frames in 10 s before, 603 after.
- Unfocused half, another TAWC window (Files) focused: 607 frames in 10 s.
- First tap on the unfocused half: lost before (it only moved focus), delivered after (4 of 4).
- Keyboard and typing in the split half work; Home, screen off and return release and rebind the surface with no render error; one fullscreen window measures the same as before (launch, video CPU).
