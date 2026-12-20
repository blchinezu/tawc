# IBus and the keyboard button: integration tests

Status: the feature is implemented (1.38.0 to 1.39.2, 2026-12-20) and documented in notes/text-input.md ("X11 programs", "IBus", "Keyboard button"), notes/gpu-programs.md and notes/launcher.md; it was tried by hand on the tablet and the IBus service has unit tests. What the plan had left: integration tests, which need the dev package (`me.phie.tawc.dev`), a test distro installed through the cache proxy, and a device run.

## Test client

An `ibus` mode for `tests/apps/x11-debug-app`: an X11 window and an IBus client in one process, talking to `org.freedesktop.portal.IBus` on the session bus with libdbus (added to the test sysroot), printing `TAWC_DEBUG` events like `wayland-debug-app`'s text-input modes: `COMMIT`, `PREEDIT`, `DELETE_SURROUNDING`, `KEY` (with the X key), and its own `FocusIn` / `FocusOut`.

## Tests

Driven through the `ic-*` broker actions (notes/text-input.md "Test infrastructure note"):

- focus raises the keyboard request; commit arrives as `CommitText`; preedit as `UpdatePreeditText`; a combined replace as `DeleteSurroundingText` then `CommitText`;
- a word committed, then Enter: the client sees the commit before the key;
- a second X11 window of the same process taking focus drops IBus focus until the client sends `FocusIn`;
- the keyboard button's key mode: with no context focused, `ic-commit-text` arrives as X keys.
