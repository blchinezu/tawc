# Input

## Touch Input

Touch events flow: Android `onTouchEvent` -> JNI `nativeOnTouchEvent` -> `calloop::channel`
-> Smithay `TouchHandle` -> `wl_touch` protocol events to client.

**Architecture:**
- `compositor/CompositorActivity.kt` sets an `OnTouchListener` on the SurfaceView. It
  dispatches DOWN, MOVE, UP, POINTER_DOWN, POINTER_UP, and CANCEL events per-pointer via JNI.
- `input.rs` holds a global `Mutex<Option<channel::Sender<TouchEvent>>>` so the JNI
  thread can send events to the compositor thread without shared mutable state.
  Uses Mutex instead of OnceLock so the channel can be replaced on compositor restart.
- `event_loop.rs` has a calloop channel source that converts `TouchEvent` into Smithay
  `DownEvent`/`MotionEvent`/`UpEvent` and calls `touch.down()`/`.motion()`/`.up()` +
  `.frame()`. Events are flushed immediately to minimize latency. The moves
  of all fingers in one Android event share one `.frame()` (`more` in
  `nativeOnTouchEvent`), and a refresh's frame callbacks wait briefly for
  its move ([rendering.md](rendering.md) "Frame clock").
- Coordinates arrive in physical pixels from Android and are divided by the current
  output scale to get logical Wayland coordinates.
- Touch-down hit-tests the host's windows top-down through each window's
  placement (`surface_at`; see [rendering.md](rendering.md) "Window
  Management"): the screen point is mapped into the window's frame, and
  smithay gets that frame's location and surface origin. The scrim under a
  dialog swallows a point that misses the dialog; nothing below it is hit.
  Each touch slot remembers the window it went down on (`touch_frames`), and
  its motion is mapped through *that* window's placement, so a drag that
  leaves a scaled or centered window keeps consistent coordinates.
  Within a window, toplevel, subsurface, and popup trees are hit in draw
  order. A surface with an explicit `wl_surface.set_input_region` only receives
  the touch if the local point is inside that region; `NULL` input region keeps
  the Wayland default of the whole surface. This matters for Firefox/WebRender:
  visible render-only child surfaces may use an empty input region, so the touch
  must fall through to the browser toplevel.
- Multi-touch is supported: each Android pointer ID maps to a Smithay `TouchSlot`.
- The seat advertises only real input capabilities. Keyboard capability is
  required for Firefox to enable text input (see text-input.md).
  `wl_pointer` has [its own section](#pointer-input) below. What touch does
  to it is [pointer emulation](#pointer-emulation): by default touch stays on
  `wl_touch` and only moves the pointer.
- Touch-down moves both keyboard focus AND text-input-v3 focus to the target's
  keyboard-focusable surface via `TawcState::set_input_focus` — they are
  conceptually one focus and splitting them invites drift. `wl_subsurface`
  targets focus their main surface because the core protocol forbids keyboard
  focus on subsurfaces; touches on non-grabbed `xdg_popup`s and on X11 menus leave
  keyboard focus unchanged. Touch does not commit or finish text input preedit. If the client
  moves its cursor, its next
  `set_surrounding_text(cause=other)` drives reactive preedit cleanup.

**GTK3 touch handling note:** GTK3 handles `wl_touch` events natively — GtkGestureMultiPress
processes `GDK_TOUCH_BEGIN` directly, and GDK's Wayland backend sets `emulating_pointer=TRUE`
on the primary touch which synthesizes crossing events for child widget routing. Hover
pointer emulation primes that crossing state (see below). When debugging
touch, check coordinates carefully — the GTK widget tree only routes events to children whose
GdkWindow allocation contains the hit point.

**Touch slop.** `CompositorActivity.dispatchTouchToCompositor` holds back a finger's moves until it leaves Android's touch slop (`ViewConfiguration.scaledTouchSlop`, 8 dp, physical px) around where it went down (`TouchSlop`, unit-tested); from then on every move goes out, the first one with the whole distance. A tap with finger jitter thus reaches clients as `wl_touch` down and up only. Android leaves the slop to each app, and GTK 3 lacks one where it matters, each case losing the click (seen as unreliable finger double taps on folders in Firefox's GTK 3 upload dialog, where the pen worked): `GtkTreeView` starts a rubber band (multiple selection, on a row not yet selected) on the first drag update of any size and claims the touch; it starts a row drag (the file chooser's list is a drag source) past `gtk-dnd-drag-threshold`, 8 logical px, about 1 mm at scale 2; and a `GtkScrolledWindow` that can scroll claims every touch in the capture phase and keeps it as a scroll once its long press is cancelled by the same threshold (`gtkscrolledwindow.c`, `scrolled_window_drag_begin_cb`). Moves held back also don't move the Hover pointer. The `Full` mode's own slop (`FULL_TOUCH_SLOP`, 8 logical px) and hold-drag's (`hold_drag.rs`) see the first move that gets through. GTK 3's double-click distance is raised separately (notes/appearance.md). Checked on the tablet (scale 2, slop 13 px) with injected double taps on a folder in Firefox's GTK 3 upload dialog, whose list did not scroll: touches drifting 5 or 10 px opened it 0 of 8 times on 1.41.0 and 8 of 8 on 1.43.1, still drifting ones 4 of 4 on 1.43.2; 17 px, past the slop, failed on both (Android calls that a drag too); in the multiple-file dialog, with the row selected or not, 9 of 9. A 600 px swipe still scrolls a Firefox page, and an 8 px drag doesn't.

## Pointer Emulation

What touchscreen input does to `wl_pointer`: `compositor/src/pointer_emulation.rs`
(state, launch overrides) and the `touch_*`/`hover_*`/`full_*` functions in `event_loop.rs`. A Settings radio group picks the global mode; the launcher entry editor's "Override pointer emulation" sets one per entry (the `pointer` field in the launcher store, notes/launcher.md). A website has None unless its entry says otherwise.

| Mode | `wl_touch` | `wl_pointer` |
|---|---|---|
| None | yes | untouched |
| Hover (default) | yes | goes where the first finger taps, no buttons; in a swipe follows it (GTK 3) or leaves; rest, then move = left drag ([drag-and-drop.md](drag-and-drop.md)) |
| Full | no | tap = left click, drag past 8 logical px = left drag, 500 ms still = right click |

**Hover.** The pointer is pinned to the touch-down surface for the gesture, like a mouse implicit grab, and after a tap rests there with no leave (crossing pairs close GTK menus). It fixes two GTK3 bugs:

- Code that polls the client pointer instead of reading touch events: Nemo's
  rubberband timer calls `gdk_window_get_device_position`, so a touch drag
  froze the band and later taps extended it.
- GTK3's cold menubar path. With forced KDE server-side decorations the
  menubar sits at window-local (0,0), and the first touch on a non-leftmost
  item opens the right popup, destroys it, and opens the leftmost one
  (seen with lxterminal and `gtk3-demo` on GTK 3.24.52; not the
  already-fixed GTK MR !8240). A pointer crossing away from (0,0) before the
  first touch avoids it; hover's enter at the tap point is one. A host
  harness reproduced it only with the KDE protocol answering `SERVER`.
  `settings::test_gtk3_demo_application_menu_*` pin both sides. This
  replaced a "GTK3 broken menus workaround" that entered/left each new
  toplevel's center.

**Swipes.** Once a finger swipes, the pointer leaves the window, unless the client may poll it (`focus_polls_pointer`: it has a `wl_pointer` of version 5 or less, which is GTK 3). A pointer inside a list that scrolls costs a restyle and a redraw for each row that passes under it: Files (GTK 4, tablet, ten one-second swipes) drew 56 to 69 frames/s at 10 to 15 ms of CPU each with the pointer there, resting or moving, and 74 to 99, mostly 90, at 5.9 to 7.3 ms with it gone (nine runs); Chromium went from 157% to 129% of a core. GTK 3 lists and Zen don't care. The next touch down brings the pointer back.

**Tooltips.** GTK 3 and 4 show no tooltips for touch (`tooltips_enabled` skips touchscreen events), but the Hover pointer is a mouse to them, resting where the finger tapped, so the tapped widget's tooltip opened half a second later and took the next tap where it covered something (the sidebar Home's "Open your personal folder" over the first file row in a GTK 3 file chooser: 0 of 3 double taps there opened the folder, 3 of 3 with no tooltip, on the tablet with 1.43.1; with the scroll stop, 1.43.2, no tooltip showed and 3 of 3 opened it). `hover_down` therefore follows its motion with a finger-source scroll stop on both axes (how a touchpad scroll ends), which hides and cancels the pending tooltip in both (`GDK_SCROLL` in `gtk_tooltip_handle_event_internal`); not for X11 windows. Only at the touch down: a scroll stop after a touch scroll could end a browser's fling.

**Full.** Every press goes through the real-mouse `pointer_button` path
(popup dismissal, keyboard focus). The left press waits until the finger
leaves the slop or lifts, so a still finger can become a long press instead.
One `Full` gesture at a time; extra fingers on a `Full` window are dropped.

**Which mode a touch gets** is decided at touch-down from the hit surface (`pointer_mode.rs`, unit-tested): what the entry of the window on that host says, else the launch override for the client's session id (`/proc/<pid>/stat`, like launch matching), else the global mode.

- The host's comes from the launch first (`nativeReserveLaunchHost`, applied by `take_launch`), which covers handoffs to a running instance and X11 (whose client is Xwayland), then from `CompositorActivity.followPointerEmulation`, which knows the window's entry and follows edits while it is open, also those that sync brings.
- The session's covers every window of the launched process tree that no entry is known for. `update_launch` records it, but not for a website: its process is the browser, which has other windows. Until 1.74.5 the session came first, so one website's override held for every window of the browser it had started, and the others' own did nothing.
- A website without a choice gets None (`WebApps.pointerEmulation`, since 1.80.0; before, the global mode), never its browser's.

Host entries go with `ActivityDestroyed`; session entries are overwritten when a new launch reuses the id. `query-state` reports `pointer_emulation` (global), `last_touch_emulation` and `touch_downs`.

## Pointer Input

Real mouse input flows: Android mouse-source `MotionEvent` ->
`nativeOnPointerEvent` -> `calloop::channel` -> Smithay `PointerHandle` ->
`wl_pointer`. Touch and pointer are separate paths end to end.

**The source split.** Android launders mouse buttons through the touch path:
a click arrives at `OnTouchListener` as `ACTION_DOWN`/`MOVE`/`UP`. So
`CompositorActivity.dispatchTouchToCompositor` splits on the event source
before doing anything else:

- `SOURCE_TOUCHSCREEN` -> `wl_touch`. A pen (`SOURCE_STYLUS`) goes to `wl_pointer` while it is a mouse ("Pen" below, the default), else to `wl_touch` like a finger.
- `SOURCE_MOUSE` (which is also what Android reports for a touchpad driving a
  cursor) -> `wl_pointer`.
- Anything else (rotary encoders, gamepads) is ignored here; game controllers have their own path, below.

Without the split a single click delivers both a `wl_touch.down` and a
`wl_pointer.button` and clients double-handle it.

Wheel (`ACTION_SCROLL`) and hover (`ACTION_HOVER_*`) never reach the touch
listener at all; `TawcSurfaceView` overrides `onGenericMotionEvent` and
`onHoverEvent` for them. The hover hook is explicit rather than relying on
Android's fall-through to generic motion.

**Buttons.** Android reports a button *bitmask*, not per-button actions, so
presses and releases come from diffing `MotionEvent.buttonState` against the
previous value; `ACTION_BUTTON_PRESS`/`RELEASE` are ignored because the diff
already covers them. `BUTTON_PRIMARY`/`SECONDARY`/`TERTIARY`/`BACK`/`FORWARD`
map to evdev `BTN_LEFT` 0x110, `BTN_RIGHT` 0x111, `BTN_MIDDLE` 0x112,
`BTN_SIDE` 0x113, `BTN_EXTRA` 0x114. A mouse side button also raises
`KEYCODE_BACK`/`KEYCODE_FORWARD`; `TawcSurfaceView` swallows those so the
click does not *also* run the Android Back policy below.

**Scroll units and direction.** Android `AXIS_VSCROLL` is positive scrolling
away from the user, Wayland's vertical axis is positive downward, so vertical
is negated; `AXIS_HSCROLL` is already positive-right and is not. One detent is
`AXIS_VSCROLL == 1.0` -> `axis_value120` 120, and 15 logical pixels in the
legacy `axis` value (libinput's wheel-click angle, which is what desktop
clients are tuned against — deliberately *not*
`ViewConfiguration.getScaledVerticalScrollFactor()`, which is density-scaled
physical pixels and would make scroll distance depend on the phone). Smithay
sends `axis_value120` to `wl_pointer` v8+ clients and accumulates
`axis_discrete` for older ones itself. No "natural scrolling" inversion is
applied — that is the client's business. A touchpad (the `InputDevice` also
reports `SOURCE_TOUCHPAD`) uses `axis_source = finger` and gets an `axis_stop`
frame after a short idle gap, which is what makes GTK's kinetic scrolling
settle.

**Focus.** Pointer motion and touch share one hit test (`surface_at` in
`event_loop.rs`), including the visible-host guard and the
`set_input_region`-honouring `WindowSurfaceType::ALL` lookup. Motion does
**not** move keyboard focus — hover is not activation. A button *press* takes
the same path as touch-down: it dismisses a menu it lands outside of and moves
keyboard/text-input focus. Smithay's default grab keeps pointer focus while a
button is held, and `PopupPointerGrab` is installed on `xdg_popup` grab.
Pointer motion is mapped into `pointer_frame`'s placement: the hovered window,
pinned while smithay reports a grab; a hit on another window during a grab is
delivered as no focus. `pointer_location` is in that window frame;
`pointer_screen_location` is the screen position, which `query-state` reports
as `pointer_x`/`pointer_y`. Scroll is not scaled.

Keyboard focus after a window change goes to the topmost focusable window on
the visible host (`first_toplevel_for_host`), so a dialog takes focus over its
parent and focus returns to the parent when it closes. Back sends close
(`xdg_toplevel.close` / `WM_DELETE_WINDOW`) to the topmost dialog, since
dialogs get no decorations; otherwise it sends `KEY_BACK` (`XF86Back`), which
browsers and file managers treat as "go back".

**Crossing.** Android synthesizes `ACTION_HOVER_EXIT` before every mouse
`ACTION_DOWN` and `ACTION_HOVER_ENTER` after the matching `ACTION_UP`. Those
are *not* mapped to `wl_pointer.leave`/`enter` — doing so wraps every click in
a crossing pair, which closes GTK menus and breaks drags. Real leaves are sent
by the compositor on Activity focus loss, surface destroy, and host switch
(`clear_pointer_focus`).

**Seat capability.** `wl_pointer` has exactly one owner,
`TawcState::sync_pointer_capability`, with two independent reasons: attached
mouse hardware and pointer emulation other than None somewhere (global or a
launch override). Neither may touch the seat
directly — smithay's `Seat::add_pointer` on a seat that already has a pointer
*replaces* the `PointerHandle`, dropping focus and any live grab. The owner
acts only on the 0<->1 transition. Mouse presence comes from Android: `MouseWatcher` enumerates `InputDevice`s, filters to `SOURCE_MOUSE` or, while a program holds the pointer, `SOURCE_MOUSE_RELATIVE` (and `SOURCE_STYLUS` while the pen is a mouse; Settings calls `MouseWatcher.refresh()` when that changes), and follows `InputManager.InputDeviceListener`, sending the aggregate over the surface-event channel so it is ordered with focus changes like hardware keys.

With emulation at its default the capability is on regardless, so the
owner only changes observable behaviour with emulation off. Capability
*removal* on unplug is legal but rare in the wild; if real clients turn out to
mishandle it, the fallback is to make the capability sticky for the session
once a mouse has ever been seen.

**Pen.** Settings' Pen card, "Use the pen as a mouse" (`Settings.penAsMouse`, on by default), makes `CompositorActivity.dispatchPenAsMouse` turn pen events (`SOURCE_STYLUS`, tool `STYLUS` or `ERASER`) into `wl_pointer` input, from the touch listener, `onHoverEvent` and `onGenericMotionEvent` alike:

- Hovering moves the pointer, so tooltips and hover highlights work. `HOVER_EXIT` is dropped as for a mouse, and the pointer rests where the pen left.
- The tip holds a button until it lifts: left, or right when the side button (`BUTTON_STYLUS_PRIMARY`) was down as it touched; a second pen button gives middle (`PenMouse.tipButton`, unit-tested). Some pens report their buttons as `BUTTON_SECONDARY`/`TERTIARY`; those map the same.
- A left tap counts as a mouse click for the keyboard gate (notes/text-input.md).
- The pen's other actions are swallowed, so Android runs no long press or context click of its own, and the surface's auto handwriting is off (API 33+) so a stroke stays a drag.

Off, the pen is a finger on `wl_touch` and its hovers are dropped. No pressure or tilt: that needs `zwp_tablet_v2` ("Pointer Work Not Done"). Open on the S23: whether Samsung's Air command takes side-button clicks while hovering, and whether Android draws the client's cursor shapes for a hovering pen.

## Cursor

Android draws the pointer sprite itself, above the app's surfaces, so TAWC
does not render a second cursor into the Wayland scene. `SeatHandler::
cursor_image` maps the client's request onto the Activity SurfaceView's
`PointerIcon` (`compositor/src/cursor.rs` -> `NativeBridge.setPointerIcon` /
`setPointerIconBitmap`, both posted to the UI thread because
`View.setPointerIcon` must run there).

- `wp_cursor_shape_v1` is advertised, so the common case is a named shape.
  Rust sends the CSS/cursor-shape name; Kotlin owns the name ->
  `PointerIcon.TYPE_*` table. Android has no sprite for a few shapes
  (`dnd-*`, single-direction resizes), so those collapse onto the nearest one.
- Hidden -> `TYPE_NULL`.
- Legacy `wl_pointer.set_cursor` with a surface (Xwayland is the main user) is
  read out of its SHM buffer and becomes a `PointerIcon.create` bitmap, with
  the hotspot smithay recorded, both scaled from the surface's logical size
  (buffer_scale and viewport applied) to physical pixels by the output scale,
  since Android draws the sprite 1:1. Re-read when that surface commits again, so
  animated cursors follow. Non-SHM cursor buffers (wlegl/AHB) are not worth
  importing — they fall back to the arrow.

The broker `query-state` action reports the live pointer and cursor —
`pointer_present`, `pointer_x`, `pointer_y`, `pointer_focus`, `cursor_shape`
— because motion, axis and cursor changes are all far too high-volume to log.
`cursor_shape` is a shape name, `hidden`, `bitmap`, or `none`.

Note a client's `set_cursor` is only honoured with the serial of a live
`wl_pointer.enter` (smithay's `allow_setting_cursor`).

## Pointer Lock and Confinement

`compositor/src/pointer_capture.rs` advertises `zwp_pointer_constraints_v1` and `zwp_relative_pointer_v1` (since 1.28.0; confinement through capture came from zizka2022's fork, the lock path is ours).

- A lock (SDL's relative mouse mode, Xwayland's warp emulation for X11 games) makes the surface's Activity call `View.requestPointerCapture()`. The lock is activated only once Android grants the capture (`onPointerCaptureChanged`), and deactivated when it ends. While captured, `setOnCapturedPointerListener` gets raw `SOURCE_MOUSE_RELATIVE` motion, summed over the batch and sent as pointer kind 4 (relative): Smithay's `relative_motion` to the pointer focus, with no absolute motion. Buttons and wheel go the usual way.
- The user always gets the mouse back: Ctrl+Alt releases the capture, and so does leaving the window. A click in the window, or coming back to it, captures again while the client keeps a persistent lock; a oneshot lock ends with the first release.
- A confinement is activated at once without capture: TAWC windows fill their Activity, and a captured mouse has no Android cursor, which ordinary apps don't draw themselves.
- Captured touchpads report absolute fingers, not relative motion; they are dropped while captured.

## Pointer Work Not Done

Deliberately out of scope so far, in rough order of usefulness:

- `pointer_gestures` (pinch/swipe) from Android touchpad gestures.
- Xwayland move/resize grabs, still stubbed with an explicit "we don't have an
  X11-aware seat path yet" (`compositor/src/xwayland.rs`). X11 clients get
  pointer events for free through Xwayland's own seat binding; only the
  WM-side grabs need work.
- A real `zwp_tablet_v2` path for pen pressure, tilt and eraser (drawing apps); today the pen is a mouse or a finger ("Pen").

Open question carried over from the design: whether removing the seat's
pointer capability on unplug is safe in the wild, or whether it should become
sticky-for-the-session once a mouse has ever been seen. Decide with a real
Bluetooth mouse — the emulator has no mouse `InputDevice` at all, so it cannot
answer it. (Our own test client, `wayland-debug-app`, treats capability
removal as fatal.)

## Simulating Touch via adb

`adb shell input tap X Y` injects touch events through the Android input framework.
Integration tests that need drag or multi-touch use the debug broker
`inject-touch` action instead. It creates normalized `MotionEvent`s against
the focused `SurfaceView`, so tests avoid hard-coded screen coordinates while
still exercising `CompositorActivity`'s MotionEvent-to-JNI dispatch.
Coordinates are in screen pixels (same space as `screencap`). The app uses immersive
fullscreen, so screen coordinates map 1:1 to SurfaceView coordinates. The compositor
divides by the current output scale to get Wayland logical coordinates.

**Debug loop:**
1. Screenshot: `adb shell screencap -p /data/local/tmp/tawc-dev/screenshot.png && adb pull /data/local/tmp/tawc-dev/screenshot.png /tmp/screenshot.png`
2. Identify target element's pixel coordinates in the screenshot
3. Tap: `adb shell input tap X Y`
4. Screenshot again to see result
5. Clean up: `adb shell rm /data/local/tmp/tawc-dev/screenshot.png && rm /tmp/screenshot.png`

Be precise -- after output scaling, UI elements are small in physical pixels. The Firefox tab
close "X" and toolbar hamburger are only ~50-60px apart.

**Keyboard key coordinates:** derive these from the current screenshot. When
the Android OSK is visible, identify the row centers directly from the captured
image.
Each QWERTY key is roughly `screen_width / 10` wide. ASDFGH keys are wider
and offset from QWERTY; ZXCVBN keys start after a wider shift key.

**Firefox UI element positions:** derive these from the current screenshot
and output scale. Do not treat these as stable across devices or scale
settings:
- Tab bar: logical y ≈ 0-20
- URL/address bar: logical y ≈ 40-70
- Content area starts at logical y ≈ 80

Convert logical coordinates to physical tap coordinates with
`physical = logical * current_output_scale`, then verify against the screenshot.

## Hardware Keyboard

Physical USB/Bluetooth/emulator keys are taken in the focused
`TawcSurfaceView.dispatchKeyEventPreIme`, before the IME stage, not through
`TawcInputConnection`. Taking them later (`onKeyDown`/`onKeyUp`) loses keys to
Gboard: it eats Backspace's `ACTION_UP` (Backspace stuck down in the client)
and commits letters as text. Keys an IME sends itself skip the pre-IME stage
and still arrive via `onKeyDown`/`onKeyUp`. The view forwards mapped `ACTION_DOWN`/`ACTION_UP` events to Rust via
`nativeOnHardwareKeyEvent(activityId, keycode, pressed, repeatCount)`.
The JNI layer translates Android `KEYCODE_*` values to Linux evdev keycodes
with `compositor/src/keymap.rs` and sends host-scoped `SurfaceEvent::HardwareKey`
events on the surface event channel. Using the surface channel keeps hardware
keys ordered with Android `FocusChanged` events and lets the compositor ignore
stale keys from background/destroyed Activities.

The compositor emits real `wl_keyboard` press/release events to the current
keyboard focus. Printable keys stay key events; clients/toolkits use normal
XKB handling to turn them into text. Accepted held keys are tracked by Activity
id so their real Android `ACTION_UP` is forwarded even if Activity foreground
bookkeeping changes after key-down. Android repeat `ACTION_DOWN`s do not create
new Wayland presses while the key is already held; Wayland clients repeat from
`wl_keyboard.repeat_info` until the release arrives. Backspace/Delete/Enter/Tab/
Escape, arrows, modifiers, letters, digits, punctuation, function keys, and
numpad keys share the same Android-to-evdev table used by IME-originated key
events. Unmapped Android/system keys return `false` from JNI so Android can
keep its normal handling.

The `hardware-key` broker action calls the Activity directly and skips the
IME stage; `text_input::test_injected_keys_bypass_ime` uses
`input keyevent` to go through real dispatch with the device's IME.

## Android Back Button

`CompositorActivity` consumes Android Back for active Wayland windows and
forwards it to Rust via `nativeOnBackPressed(activityId)`. The compositor
decides from Wayland state, in this order:

1. If the host has an active grabbing `xdg_popup`, dismiss only the topmost
   grabbed popup (`PopupUngrabStrategy::Topmost`). Do not dismiss the whole
   popup stack; nested menus should peel back one layer at a time.
2. Else if the host is fullscreen / immersive, restore it to maximized. This
   clears the xdg fullscreen state, sends a maximized configure, and asks
   Android to show system bars again.
3. Else if the topmost window is a dialog (Wayland child toplevel or X11
   transient), send it close, as its missing title-bar button would.
4. Else inject one `KEY_BACK` (`XF86Back`) press/release into the focused
   keyboard target. Browsers and file managers navigate back on it; Escape
   would only cancel.

Back is host-scoped. The `activityId` must still be the foreground host; stale
events for destroyed/backgrounded Activities are ignored. A popup must belong
to the Activity that received Back before it is dismissed; otherwise the policy
falls through to that host's later steps. `CompositorActivity`
uses a default-priority `OnBackInvokedCallback` on API 33+ so transient Android
UI such as the IME can consume Back first, and the legacy `onBackPressed`
override on older supported Android versions.

## Game Controllers

Controller input never reaches Wayland: it goes to Linux apps as evdev joysticks at `/dev/input/event0..3` ([gamepads.md](gamepads.md)). `TawcSurfaceView.dispatchKeyEventPreIme` and `onGenericMotionEvent` offer every event to `me.phie.tawc.gamepad.Gamepads` before the hardware-key and pointer paths. It takes gamepad buttons and D-pad keys from a controller device and that device's joystick MotionEvents, and nothing else, so keyboards (arrows included), mice and Android Back behave as above. Taking the events also keeps Android from synthesizing D-pad keys from sticks and hats, and from its `BUTTON_B` -> Back fallback.

