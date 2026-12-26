# IBus and keyboard button tests never ran on a device

`tests/integration/tests/ibus.rs` covers IBus typing and the keyboard button's key mode (notes/text-input.md "IBus", "Keyboard button"): text and preedit, a refused replacement, a word before the Enter typed after it, focus moving to a second window of the program, and key mode in a password field and in a plain X11 window. They were written on 2026-12-25 and compile. Their client (`x11-debug-app ibus` and `keys`) was tried on the PC under Xvfb against a stand-in IBus service, where it behaved.

What is missing is a run on a device: they need the dev package, a distro in it and a `full` sysroot with libdbus, both of which come through the cache proxy. On the tablet that was left open on 2026-12-25: the proxy isn't set up there, and the user asked why a dev build is needed at all. The features themselves were checked by hand there with the release build (notes/text-input.md "Checks").

When the suite runs somewhere next: `scripts/run-integration-tests.sh ibus`. Expect to adjust details such as when the keyboard button shows in test mode. The existing sysroot is a `prod` one that production builds use too; build the `full` one in a separate checkout, or its newer packages end up in them. Delete this file after the first green run.
