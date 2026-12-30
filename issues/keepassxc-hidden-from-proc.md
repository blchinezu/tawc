# KeePassXC is missing from TAWC's process scans

KeePassXC marks itself non-dumpable (`prctl(PR_SET_DUMPABLE, 0)`) to protect its memory. Android mounts `/proc` with `hidepid=2`, which then hides its `/proc/<pid>` from the app too, though it runs as the same user. Signals still reach it. Seen in a container with that mount option (2026-12-30), where it cost Auto-Type its dialog; the rest here is from reading the code, not tried on a device.

Everything that lists `/proc` doesn't see it:

- The task manager and the memory figures leave it out.
- It is never paused or throttled in the background (`app_group.rs` finds no process for its window).
- Exit and "is anything running" (before bind changes, export, delete) miss it. Closing its window ends it as usual; one that stays without a window (its tray and minimize options) would survive Exit of its distro while others run.
- `SwipedWindows` takes it for ended at once.

Making `PR_SET_DUMPABLE` a no-op in tawcroot would fix all of it, but takes away the protection against other programs of the distro, so that is the user's decision. Otherwise TAWC knows its pid from its window and its bus connection, and can add it to the scans from there.
