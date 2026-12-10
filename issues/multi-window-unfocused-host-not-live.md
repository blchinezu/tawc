# Unfocused split-screen windows don't update

In split screen or pop-up view, a TAWC window that is visible but not focused is treated like a backgrounded one: its toplevels are configured Suspended and un-Activated, it gets no frame callbacks, and the frame tick only renders the focused host (`DesktopRegistry::visible_host_id` is the focused host). `render_changed_host` draws it once on every surface create/resize, so it shows its last frame instead of black, but it stays frozen until tapped: video playback and page loads in the unfocused half don't show.

Reported on Galaxy S23 Ultra (One UI 8.5, Android 16) with Debian's Firefox, 2026-12-06, together with the black-window-on-resize bug that `render_changed_host` and the `isChangingConfigurations` check in `CompositorActivity.onDestroy` fix (notes/multi-activity.md "Resizes and Activity recreation").

## Fix shape

Track visibility separately from focus. A host with an EGL surface is visible (a SurfaceView's surface exists only while its window is shown). Visible hosts render and get frame callbacks; focus only drives `Activated`, keyboard and text input; `Suspended` follows "no surface". The focused-host projection has ~27 call sites (input picking, output mapping, presentation feedback, launch first frame), and each needs a decision. The single `wl_output` would be mapped into every visible host's `Space` (smithay keeps output state per space).
