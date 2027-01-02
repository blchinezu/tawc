# Rendering, Window Management, and Coordinate System

## Emulator shader translator quirk (dead `samplerExternalOES` text)

The x86_64 emulator's guest GL driver ("Android Emulator OpenGL ES
Translator") scans shader source textually without honouring the
preprocessor: a `uniform samplerExternalOES tex;` declaration inside a
*disabled* `#if defined(EXTERNAL)` branch makes it treat `tex` as an
external sampler. The non-external texture program variants then sample
the unbound external target and draw opaque black — SHM surfaces
rendered black while AHB/external surfaces worked, with zero GL errors
(upload, FBO readback, and completeness all checked out; only in-shader
sampling failed). It reproduces in the app process but not in a minimal
standalone binary using identical GL calls, so probe results can mislead.

The smithay fork's `texture_program` works around it by resolving
`#if defined(X)` / `#else` / `#endif` against each variant's define list
before compiling (`strip_disabled_branches`), so the driver never sees
disabled branches. This covers smithay's stock shader and TAWC's
custom shaders. Only that plain `#if defined(X)` form is resolved, so
new shaders should stick to it for anything sampler-related.

## Background Color

The compositor clears every frame to a flat color matching the rest of the app UI. Keep Rust `BACKGROUND_COLOR` in `render.rs` and Android resource `tawc_window_bg` (`#1B1B22` in dark mode) in sync.

## Window Management

Root toplevels are configured as maximized at their host's logical size (`round(physical_size / output_scale)`), with `bounds` set to the same size. Child toplevels (`xdg_toplevel.set_parent`) get no size, no `Maximized`, and `bounds` = host size, so they pick their natural size; X11 transients keep their requested size clamped to the host. GTK3 ignores `bounds`, so a Wayland dialog whose committed size still overflows the host is configured clamped to it per side on that commit (`window_fit::dialog_size`; the host's shape grown if its minimum size can't fit): GTK3's file chooser opens at about 800x600 and was otherwise scaled to half size on a portrait phone. The xdg-decoration and legacy KDE server-decoration protocols are implemented to suppress desktop titlebars; TAWC presents each Linux toplevel as an Android app surface.

smithay reports a new xdg toplevel before its `set_parent`, so
`XdgShellHandler::parent_changed` moves a toplevel onto its parent's host and
reconfigures it. The Activity for a freshly minted host is spawned after the
dispatch (`pending_activity_spawns`), so a dialog never flashes its own task.

**Placement** (`placement.rs`): every window is drawn through a per-window
transform `screen = offset + window_pt * scale`, recomputed from its geometry
(`Window::geometry()`, which leaves out CSD shadows) whenever it is needed:

```
s      = min(1, H.w / g.w, H.h / g.h)
offset = (H - g.size * s) / 2 - g.loc * s
```

So too-big windows are scaled down to fit and centered, small ones centered,
and a maximized window filling the host gets the identity. Child toplevels
are centered the same way, above a black 50% scrim drawn just below the
topmost one. Popups and subsurfaces inherit their root window's transform.
X11 override-redirect windows (menus, tooltips) are placed at their X position
relative to their `WM_TRANSIENT_FOR` window, else the topmost window below
them, through that window's placement. A dialog's parent, mapped again, keeps
its dialogs above it (`DesktopRegistry::map_window_to_host`). The visible
host's placements are in `query-state` (`windows=`, `scrim=`).

A toplevel whose minimum size (xdg_toplevel `set_min_size`, X11 `WM_NORMAL_HINTS`) doesn't fit its host is configured to the host's shape grown until it does (`window_fit::fill_size`, capped at 4x), so `s` scales it down to fill the host instead of leaving bars: Firefox is never narrower than 450 px, wider than a phone's portrait pop-up window. A window within a pixel of the host's shape covers it rather than leaving a hairline (`window_fit::fit_scale`). Wayland toplevels are re-checked on every commit, X11 ones when `WM_NORMAL_HINTS` changes. Host-testable: `rustc --edition 2021 --test compositor/src/window_fit.rs`. An X11 window larger than the display also needs an X screen of its size: [xwayland.md](xwayland.md), "Windows larger than the display".

**The on-screen keyboard never changes a window's scale** (since 1.56.4). Until then a window whose minimum height didn't fit above it was scaled down like any other: Zen wants 495, a tablet held sideways has about 380 left above the keyboard and a phone 240, so a GUI scale of 2.0 became 1.52 and about 1.0. Now `CompositorActivity` also tells what the keyboard takes from the Surface's height, and `window_fit::Area` carries the height with and without it: `s` comes from the full height, the window is configured as low as it can be, and what then doesn't fit is moved up (`OutputHost::pan`) just far enough for the text cursor. The cursor's place is text-input's `set_cursor_rectangle`; for programs that don't send it (X11, IBus) it is the last press before the keyboard came (`TawcState::follow_caret`). It doesn't move under a finger or a held button. X11 dialogs keep their size and only move. Measured on the tablet, scale 2.0, sideways, with a GTK 3 window at least 640 high: 1.2 before, 2.0 now, as Wayland window, X11 window and dialog; taps land where they should.

Downscaled windows are sampled with smithay's texture shader filtering; a
per-window fractional `preferred_scale` (so clients render at the physical
size) is not implemented.

## Popup and Subsurface Positioning

Popup surfaces (xdg_popup) are tracked via Smithay's `PopupManager`. On `new_popup`, we
compute constrained geometry using `PositionerState::get_unconstrained_geometry()` and send
a configure. The constraint target is the visible host rect mapped into the root window's
frame through its placement, minus the root's geometry origin and the parent popup chain
(`TawcState::popup_constraint_target`). A popup is not re-constrained if its window's
placement changes while it is open. The PopupManager handles the popup tree hierarchy and provides popup positions
relative to their toplevel root.

**Note:** Firefox uses wl_subsurface (not xdg_popup) for its dropdown menus. Both paths go
through Smithay's desktop window surface collection.

## Wayland subsurface z-order

Firefox with WebRender creates two wlegl surfaces per window: a toplevel (main
thread, holds the `xdg_toplevel` role plus a placeholder buffer) and a
subsurface covering the full window, into which WebRender renders the actual
chrome + page content from the Renderer thread. The subsurface is above the
toplevel by default (Wayland z-order), so the subsurface's pixels must overlap
the toplevel's placeholder.

Both wlegl and SHM surfaces now use Smithay's desktop render-element path.
`render_frame` walks the host's `Space` in z-order and asks each window for
`WaylandSurfaceRenderElement`s at its placement, so Smithay owns the
parent/subsurface/popup ordering within a window. Firefox must still render the WebRender subsurface above the
toplevel placeholder; the integration pixel tests cover this through the
Smithay element path rather than TAWC's old reversed draw list.

## Smithay Renderer State

TAWC feeds committed renderable buffers into Smithay's `RendererSurfaceState`
with `on_commit_buffer_handler`. The Smithay fork has a compositor-provided
external buffer hook under
`smithay::backend::renderer`: TAWC wraps `android_wlegl` and
`tawc_gfxstream` AHB buffers in `ExternalBufferData`, reports their size,
alpha, and y-inversion metadata, and imports them through
`GlesRenderer::import_buffer`.

AHB import still lives in tawc. `WleglBufferData` owns the
`AHardwareBuffer`, carries an `AhbTextureImporter`, and creates the GL texture
from `ExternalGlesBuffer::import_gles`. This keeps Smithay generic: it sees a
renderable external `wl_buffer`, not Android allocation details.

A texture holds its buffer's memory (15.7 MB at 2560x1536), and Smithay only frees dropped textures when it draws. After the last visible window closed, or a hidden one, no draw came and up to three buffers stayed. So when buffers were destroyed and no refresh is due, `after_dispatch` calls `LazyRenderState::free_textures`.

SHM buffers also use Smithay's renderer import helper. TAWC no longer keeps
parallel per-surface SHM or WLEGL texture maps; diagnostics that need attached
buffer counts read Smithay renderer surface state for mapped desktop windows.

Rendering asks each window in a host-local Smithay `Space<Window>` projection
for its render elements at physical location `round(offset * output_scale)` and
scale `output_scale * s`, then wraps each `WaylandSurfaceRenderElement` in TAWC's custom
`RenderElement<GlesRenderer>` to preserve SHM/AHB tinting and forced-opaque
shader policy. Smithay sizes surface elements from the scale passed at *draw*
time, so the wrapper multiplies that by the window's `s`; locations were
already computed at the combined scale. The scrim is a
`SolidColorRenderElement` in the same list. Smithay owns window ordering, popup/subsurface collection,
surface geometry, viewport handling, and damage inside those elements; TAWC
still owns Android host selection and the final shader uniforms. The
frame/output transform owns the framebuffer Y flip; the wrapper leaves Smithay
element geometry and buffer transforms intact.

TAWC maintains one `Space<Window>` projection per Android host for xdg and X11
windows. Android foreground/background events map the advertised Smithay
`Output` only into the foreground host's space and keep that output sized to
the foreground host. The render loop draws only that foreground host; frame
callbacks are sent only through `Window::send_frame` for windows in that visible
space. Smithay owns popup/subsurface traversal and output visibility
bookkeeping while TAWC keeps Android Activity policy.

Smithay `Space` locations are window-geometry locations. TAWC maps each window
at `window.geometry().loc` so the underlying `wl_surface` origin sits at the
`Space` origin: `Space` holds every window in its own *window frame*, and the
placement transform is applied only at render and input time.

For input, touch and pointer picking map the screen point into each window's
frame through its placement, top-down, and ask
`Window::surface_under(WindowSurfaceType::ALL)` (see [input.md](input.md)).
Keyboard and text-input focus policy remains TAWC-owned after the surface has
been picked.

`tests/integration/tests/rendering.rs` contains a raw-screenshot pixel test
for a deterministic SHM pattern. It catches output-scale, y-orientation, and
basic placement regressions in the Smithay element path.

## Coordinate System

**This is subtle. Do not "fix" without understanding.**

1. **Logical vs physical:** Subsurface positions (from `wl_subsurface.set_position`) and
   popup positions (from xdg_positioner) are in logical (surface-local) coordinates.
   The renderer works in physical pixels. Convert logical edges through
   `OutputScale` and round the physical edges.

2. **Y-axis flip:** TAWC creates the `GlesFrame` with
   `Transform::Flipped180`, so Smithay render-element geometry stays in normal
   top-left desktop coordinates. Do not flip each element's destination rect.
   Per-surface buffer transforms stay owned by `WaylandSurfaceRenderElement`
   and are passed through when the wrapper draws with TAWC's tint shader.

3. **Window frame vs screen:** smithay (`Space`, popups, subsurfaces, seat
   focus origins and event locations) works in each window's frame, root
   surface origin at `(0,0)`. Host logical "screen" coordinates are
   `placement.offset + window_pt * placement.scale`. Convert only at the
   edges: rendering, incoming input, popup constraint targets.

4. **Surface size follows the wl_surface spec:**
   - `surface_logical_size = wp_viewport.dst` if set, otherwise
     `buffer_size / buffer_scale`.
   - `surface_physical_size = surface_logical_size * output_scale`.

   Both `wp_viewporter` and `wl_surface.set_buffer_scale` matter here:
   - **vkcube / weston-simple-egl** allocate buffers at the configured logical
     size with `buffer_scale=1` and no viewport. The compositor scales that
     logical-size buffer to the physical output.
   - **Fractional-scale-aware GTK / Firefox / GTK4** learn the scale from
     `wp_fractional_scale_v1.preferred_scale`, allocate a physical-resolution
     buffer, and use `wp_viewport.set_destination(logical_width, logical_height)`
     to describe the logical surface size. Integer-only clients see the
     rounded-up fallback in `wl_surface.preferred_buffer_scale` and
     `wl_output.scale`.

   **Firefox specifically requires `wp_viewporter`** — Firefox's WebRender
   renders into a HiDPI subsurface but commits `buffer_scale=1`, relying on
   `wp_viewport.set_destination` to set the on-screen size. Without
   viewporter Firefox triggers `FEATURE_FAILURE_REQUIRES_WPVIEWPORTER` and
   ends up with a 2×-oversized surface.

   Smithay renderer surface state applies this size model for rendering and
   hit testing.

Every host has its own scale (`OutputHost`): `scale` is Surface pixels per logical pixel, for everything drawn; `screen_scale` is screen pixels per logical pixel, for input and the pointer icon. They differ when the app's resolution is below 100% ([battery.md](battery.md) "Resolution and GUI scale"). `TawcState::output_scale` is only the app-wide GUI scale of the main screen, for hosts there without their own. All are `OutputScale`s, not integers. Do not hardcode a scale elsewhere.

## Frame clock

Rendering follows Android's display vsync, on demand (`vsync.rs`,
`event_loop.rs`):

- A process-lifetime `tawc-vsync` thread owns an `ALooper` and its `AChoreographer`; each compositor run attaches a fresh channel. It never exits because the NDK keeps the choreographer in a destructor-less `thread_local`: a thread per run leaked 4 fds per cycle (`test_compositor_cycles_do_not_leak`). The compositor arms one vsync at a time (`Vsync::request`); the callback sends its timestamp (`CLOCK_MONOTONIC` ns) and, from Android 13 on (`AChoreographer_postVsyncCallback`, looked up at runtime), the deadlines for its picture over a calloop channel. While ticks come at every refresh the callback posts the next one itself, so arming doesn't wake the thread each time.
- `event_loop::after_dispatch` runs after every dispatch: activity spawns, Xwayland service, X11 association catch-up, dead window/popup/text-input cleanup, focus update on `toplevels_changed`, flush. It then arms vsync if there is something to do (`needs_refresh`). Code that dirties state never arms anything itself.
- A vsync tick (`frame_tick`) first sends `wl_surface.frame` done to the
  shown hosts' windows and flushes, then renders the shown hosts if
  `needs_render`. Callbacks first give clients the whole period: sending
  them after render+swap (3–4 ms at 120 Hz) cost Firefox ~3 fps. Replies
  are dispatched only after the tick, so the render can't see half a
  frame. Every successful render answers `wp_presentation` feedback,
  including direct ones (host register/resize): GTK4 lost a Ctrl+V paste
  (`test_gtk4_widget_factory_copy_paste_and_text_input`) when a resize
  render left its feedback pending. Callback and presentation times are
  the vsync timestamp; presentation uses flag `VSYNC`, the output period
  as `refresh`, and an estimated MSC.
- A destroyed surface or popup sets `needs_render`: GTK 3 closes menus and popovers without a last commit, and one whose window didn't change stayed on screen (until 1.51.1).
- Every commit sets both `needs_render` and `frame_callbacks_pending`. They are separate because Register/SurfaceChanged render directly and clear `needs_render` without sending callbacks.
- **A callback must never get lost**: a refresh uses `frame_callbacks_pending` up even for a window it can't reach yet (its host has no surface, or its X11 window isn't tied to it). So whatever makes a window reachable sets the flag again: Register, SurfaceChanged, getting the focus, a late X11 association (since 1.71.14). Xwayland sends no further picture of a window, not even at its new size, before the last callback came. Sublime Text opened while the keyboard was closing could keep its first, low picture that way, with grey bars above and below until something else caused a refresh. Reproduced in a lab with the real Xwayland and Sublime by dropping that one callback (stays 1080x1300 in 1080x2200, full size as soon as it comes); which of the ways lost it on the phone was not observed. On the tablet with the fix: 20 starts from the search field with the keyboard closing, 16 of them in portrait, all full size (2026-12-28).
- A window that is behind gets its callback early (`late_callback.rs`): when a shown window's commit asks for a frame callback more than one refresh (and less than six) after its last one went out, the callback is sent at once instead of at the next tick. A client whose frame takes longer than a refresh otherwise idles from its commit to the next tick and settles on every second refresh. Only root surfaces of windows are tracked; a client that keeps up, or that was idle, never triggers it. Measured on the Lenovo tablet (120 Hz): Files' fling replay 846 to 1,075 frames in 20 s at the same CPU, Firefox 0 early callbacks and unchanged, Chromium (software) unchanged. The frame stats report counts the early callbacks.
- **Client GPU fences** (`wlegl::block_until_drawn`): a commit whose buffer the client's GPU is still drawing waits for its fence. For a surface that is being drawn the next refresh looks at the fence, before the callbacks go out, instead of the event loop waking for each; a client that is behind, and a surface not on screen yet, still get the wakeup.
- **Late draw**: once something has moved at the full rate for a while (`pacing::Motion`, 26 of 32 refreshes, so no 60 fps video on 120 Hz), the draw waits within its refresh until shortly before Android's deadline, at most half a refresh, less the slowest recent draw and a margin (`pacing::draw_at`). Android shows the picture at the same time either way; the app's frame gets longer to arrive. Without a deadline from Android it draws at once. The next vsync is armed before the put-off draw, not after it: a draw that ended past the next vsync (a few in a hundred) otherwise left that refresh without a tick, which was where the late frames of the first version came from.
- **Frame queue, one shorter** (`frame_queue::shorten`, `pacing::Surplus`): an app frame that came late once leaves that surface's queue one frame deeper, and every later frame a refresh later on screen. When the waiting frame was ready at least 2.5 ms before the draw 40 times in a row, the frame before it is skipped once. If a refresh then goes without a new frame, the next time takes twice as long, up to about 40 s of motion; 1,200 frames on time reset that.
- **Calm windows** (`pacing::Tempo`, since 1.54.0): a window that nobody has touched for half a second and in which only small things move gets 60 frame callbacks per second on a faster display. Small is less than a tenth of the window's pixels in every single picture. Everything behind the callbacks halves with them: the program, TAWC, SurfaceFlinger. Any input, or one large change, brings the full rate back at once. A fling, a page transition or a game change much more per picture, so they never get there. A program that only asks for callbacks and draws nothing counts as well. One that draws between 8 and 70 pictures per second doesn't: that may be a small video, and 24 per second would look uneven at 60. Displays up to 90 Hz are left alone. While all windows on screen are calm, the compositor also doesn't ask for the vsync in between (`skipped_until`): a timer asks for the one after it.
- **The finger's move first** (`pacing::TouchWait`): with a finger moving, the tick waits up to 1.2 ms after the vsync for this refresh's move from Android's UI thread, sends it and then the callbacks, so a program that draws on its callback uses the current position. After four waits in a row without a move it stops waiting for a second.
- Idle (nothing committed, nothing dirty, or no visible bound host) means
  no ticks and no wakeups. What waits for a time (`check_idle`, Xwayland
  start retries, the X11 keyboard button, a window becoming still) sets
  one shared one-shot timer (`wake_by`). `nativeStopCompositor` wakes
  the loop through a `LoopSignal`, since dispatch blocks without timeout.
- `query-state` reports `vsync_ticks`, `last_vsync_ns`, `vsync_period_ns`
  (shortest tick gap over the last 32 ticks), `tick_latency_max_ns`
  (worst vsync-to-tick-done over the same window; near the period means
  the compositor itself drops frames) and `output_refresh_mhz`.
  `helpers::assert_client_at_refresh_rate` divides frames by vsync-clock
  time, so adb latency doesn't skew it.

Measured (fps over vsync-clock time, one tick per frame):

| Device | Rate | weston-simple-egl (window / `-f` / `-b`) | vkcube | es2gears (Wayland / X11) | Firefox rAF page |
|---|---|---|---|---|---|
| 60 Hz phone | 60 | 60 | 60 | | |
| Pixel 9 Pro | 60 (Smooth display off) | 60 | | | |
| Pixel 9 Pro | 120 | 120 / 120 / 120 | 120 | 120 / 120 | 117.5–118 (Firefox rAF 120) |

Worst tick latency at 120 Hz: 3–5 ms of 8.3. The old 16 ms re-armed
timer gave ~55 fps at 60 Hz. Firefox's shortfall is its commits
occasionally missing a vsync; it was 115 with callbacks sent after
render.

Not done: real present times for clients from
`EGL_ANDROID_get_frame_timestamps` (`HW_COMPLETION`); the frame stats
use them.

## Partial drawing

TAWC redraws only the part of the screen that changed, for every program (`partial_draw.rs`, `render::render_frame`, since 1.51.0). Before, the damage only decided whether to draw at all, and any change redrew all 3.9 megapixels of the tablet.

- **What changed:** Smithay's `OutputDamageTracker` names the areas that differ from the last frame. TAWC joins them to one rectangle, 4 pixels wider on each side for filtering.
- **What the buffer misses:** `EGL_KHR_partial_update` tells how many frames ago the next buffer was drawn; `History` adds the areas of the frames since. Android's queue had 7 buffers on the tablet at 120 Hz, so it keeps 12 frames. Smithay's own support needs `EGL_EXT_buffer_age`, which Mali doesn't list, and its tracker shortens the older damage at age 1.
- **Drawing:** `eglSetDamageRegionKHR` with that one rectangle, then background and windows within it, then `eglSwapBuffersWithDamageKHR`. A whole frame names its region too: Mali answers age 0 for buffers drawn without one.
- **Texture coordinates in full precision:** TAWC's two texture shaders had them in half precision. Harmless at the corners of a whole window (0 and 1), but the corners of a part get rounded, which shifted the picture by up to half a pixel.
- **When not:** without the extensions, after a failed draw, and when the Surface or its size is new, the whole screen is drawn as before.

Measured with Zen on the Lenovo tablet at 120 Hz (2026-12-24), GPU time from the swap to the finished picture:

| What moves | changed | whole | in part |
| --- | --- | --- | --- |
| a 48 pixel box | 3.8% of the screen | 1.6 ms | 0.45 ms |
| half the page | 46% | 1.6 ms | 0.95 ms |
| the whole page | 94% | 1.7 ms | 1.6 ms |

TAWC's CPU per frame and the time until a picture shows are the same.

**Check:** `frame-stats.whole` ([performance.md](performance.md) "How to measure") forces a whole redraw; the screen before and after it must be the same. Done on the tablet after random small changes and normal use: Zen, Firefox, Chromium (software), Files, a GTK 3 program with popover, menu and dialog, Impress, xterm, VLC; also turned, with the keyboard, in split screen (rounding of up to 4 of 255 there) and at 75% resolution. Done on the S23 (Adreno 740) on 2026-12-25 with Mousepad, Files, Zen, Chromium (software), xterm, Impress, VLC and Firefox with the keyboard: no difference but the clock, the caret and rounding of 1 to 2 of 255. There a small change draws 1.0% of the screen, 0.5 instead of 1.0 ms of GPU time per frame, 3% instead of 5 to 7% GPU load.

## Refresh rate

`TawcState::output_refresh_mhz` is the single output mode's refresh
(default 60 Hz). `CompositorActivity`:

- requests the display's fastest mode in `surfaceCreated`:
  `preferredRefreshRate` + `Surface.setFrameRate(…, DEFAULT)` on API 30+,
  `preferredDisplayModeId` on 29. Without a request Android keeps the app
  at 60 Hz on a faster panel.
- asks for the slowest rate that shows the window well enough, API 30+ (`display_speed.rs`, `setDisplayRate`; since 1.57.17 in this form). The rates come from the display (`Display.ratesMhz`: its modes at the size of now, and the steps of an adaptive display on API 36), nothing is hardcoded. What counts is how many pictures TAWC draws per second and how many of them change more than 1/20 of the window; the display goes down after three seconds without input. Only input gets more than half of the fastest rate (user, 2026-12-26; `Speed::most`, `RefreshRate.unusedMhz`): 60 of 120, 72 of 144. Without exactly half it is the next slower one, but none below 60; without that the slowest above, 60 of 90. A minimum above half stays:

  | What is drawn per second | Rate asked for | On the S23 |
  |---|---|---|
  | input, a window that just opened | the fastest | 120 |
  | 24 or 30 fps video (23.976 and 29.97 too) | the slowest multiple of it, once or more | 24, 30 |
  | 50 fps video | a multiple of it, else 60 | 60 |
  | 25 fps video, anything else | a multiple of 60 | 60 |
  | up to 22 pictures, or only small things move | from 29.5 up | 30 |
  | up to 11 pictures (a terminal's status line) | from 19.5 up | 24 |
  | up to 5 pictures (a caret, a clock) | the slowest | 10 |

  - A video is found by its beat: the share of 24, 25 or 30 (48, 50) beats per second that have a large picture within 9 ms. Counting pictures isn't enough: YouTube's dark theme draws a glow around the video about 15 times per second, out of step. Real videos reach 93 to 100%, chance 94% for 30 and 89% for 24, so the limits are 95 and 90.
  - 48 fps would get 48 Hz, but in Zen on a 60 Hz display only 88% of its beats have a picture, and chance reaches 90: such a film runs at 60. 50 fps reaches 100% (film at 5/3 speed, 2026-12-26).
  - The minimum refresh rate chosen for a distro or an app ([battery.md](battery.md)) shortens the list of rates (`RefreshRate.from`); the rules stay the same. The default is 24 Hz since 1.58.2, so the last row of the table is 24 as well until someone picks 10. TAWC's own home and terminal follow the open distro's.
  - Touch, pointer, key, back and gamepad (`nativeOtherInput`, at most once a second) bring the full rate back at once. Without input, a still window goes up with the second refresh in a row that has a large picture, 24 and 30 Hz with the sixth.
  - At a video's own rate nothing can be seen to draw more than that. So a gap of 250 ms ends it (a pause, the next video loading), and every 30 s the display runs at the most it may without input for a second to see whether it is still that video. For 24 fps that was the fastest until 1.58.3, an even multiple; at 60 Hz that second is as uneven as any 24 fps film there.
  - Android may give another rate than asked. If the video doesn't come evenly at that one, TAWC doesn't ask for it for 5 minutes (`Speed::given`).
  - ttyd draws its terminal with WebGL, so the whole page is new for every character: how often counts there, not how much.
  - Terminals never get more than 60 Hz: programs with `TerminalEmulator` in their `.desktop` file (`NativeBridge.setTerminal`) and TAWC's own terminal tab.
  - TAWC's own windows follow the same rules without the videos (`OwnSpeed`, `OwnDisplayRate`): home and terminal since 1.57.17, the other screens since 1.59.0 (`TawcActivity`). They asked for nothing before, which on the S23 means 120 Hz all the time. A dialog is a window of its own and still asks for nothing, and the screen under it doesn't either, or it would slow down the notifications pulled over it.
  - What programs send themselves is no input: an IBus client's calls, and `finishComposingText`, with which keyboards answer a caret that a program moved.
  - `Activity.onWindowFocusChanged(false)` can come without a later `true` while the window has the focus (a launch that pauses and resumes the Activity): ask `decorView.hasWindowFocus()`.

  Programs aren't told: the lower rate reaches the compositor as "for now" (`nativeSetOutputRefreshRate`), which uses it for its own timing (`output_refresh_period`) and leaves `wl_output.mode` and `Settings.outputRefreshMhz` alone. The same for the second in which the display is on its way back.
  **Input at 10 Hz:** TAWC and the program would each wait for a refresh, 290 to 410 ms from a tap to the new picture against 50 to 90 from 60 Hz. So after input on a slow display (refreshes more than 20 ms apart) TAWC sends up to two frame ticks of its own (`Pace.hurry`), until Android's come fast again: 10 to 115 ms. While slow, only the surface states the wish: the window's changes with its next frame, which is a slow one.
  **Samsung's keyboard** has `preferredMinDisplayRefreshRate=60` in its window, so nothing below 60 is given while it is up. Android drops a minimum that is above the maximum: `preferDisplayRate` sets the window's hidden `preferredMaxDisplayRefreshRate` to 59 then (through a `Parcel`, checked with `toString()`; without the field nothing changes). When the keyboard appears, a wish for 60 is dropped as well and a touch gives 120 Hz for 3 s, so there the maximum is 60.5.
  **Other apps on the screen:** Android takes the fastest wish. Checked on the S23 on 2026-12-26 with TAWC still and in front, asking for 10 Hz: Chrome's floating video at 24 and 60 fps and a drawn one at 30 keep all their pictures (60 Hz), over the app list, the terminal and Zen; a page that moves beside TAWC in split screen gets 60, as beside Android's Settings; a film in Zen beside TAWC's still terminal shows all 24 pictures, whichever has the focus.
  Brightness (30, 230 and 255 of 255) and power saving change nothing there. Motion smoothness "Standard" makes 60 the fastest, the slower ones stay.
  S23 Ultra (One UI 8.5, 2026-12-25/26): `dumpsys display` says `mIgnorePreferredRefreshRate: true`; `Surface.setFrameRate` works, and SurfaceFlinger lets the window's `preferredRefreshRate` override it. Modes at 1080x2316: 120, 96, 60, 48, 30, 24, 10 Hz, but SurfaceFlinger's `PrimaryFrameRates` lack 48 and 96, and an app that asks for 48 while it draws gets 40 (uneven for a film: pictures stay one or two refreshes; a still window does get 48 and 96), 60 with `FIXED_SOURCE`, 120 with `preferredDisplayModeId`. `peak_refresh_rate` does force 48 from outside. `min_refresh_rate` does nothing.
  Pictures on time there, in Zen: 24 fps at 24 Hz 479 of 480 refreshes, 23.976 fps at 24 Hz 1434 of 1441 (60 s), 30 fps at 30 Hz 597 of 600, 60 fps at 60 Hz 1196 of 1201. 120 Hz is back about 70 ms after a touch. A picture reaches the screen two refreshes after the one it was drawn in, at every rate: 78 ms after the program's commit at 24 Hz against 20 ms at 120, so the sound of a film is that much further ahead. Drawing earlier in the refresh doesn't help (tried: Android shows it no sooner, and frames queue up). The gain is in [battery.md](battery.md).
  Lenovo's Tab P11 Pro Gen 2 (Android 14) ignores every app's request, up and down (`preferredRefreshRate`, `preferredDisplayModeId`, all forms of `Surface.setFrameRate`): it runs at the user's own setting, `min_refresh_rate`. Android lets only apps with `targetSdk` 22 or lower write that, so TAWC can't. A second app for it was tried on 2026-12-25 and rejected by the user: no companion apps.
  **Films on a display that stays fast:** on that tablet a wish for 60 Hz only makes Android leave out every second refresh for TAWC (`dumpsys SurfaceFlinger`, `FrameRateOverrides`); the display stays at 120. For a film that is all loss: 24 fps don't divide 60, so pictures stay 4 and 6 refreshes in turns, and one that comes a little late waits twice as long. The user noticed (a film in Jellyfin's web app, 2026-12-29). So since 1.72.9:
  - `Display.panelMhz` (`mode.refreshRate`) says what the display really runs at. If that is still the fastest two seconds after a slower wish (`Speed::watch`), a video gets every refresh, and only a video. In a long film it is asked again for half a second, after 5 minutes, 20 and 80. A display that got slower since the wish follows it, whatever has it fast for a moment, so nothing changes on the S23, where the mode itself switches to 24 Hz.
  - There a film is found by the number of its pictures (`likely`): at 60 Hz they come too unevenly for the beat that finds one elsewhere. What turns out to be none isn't tried again for 10 s, then 20 and 30; one that lasted may be followed by the next at once.
  - Each picture gets the time it is to be seen (`pacing::Beat`, `eglPresentationTimeANDROID`), as video players do: an even beat, four refreshes after the one it is drawn in, slowly following the program's clock. Zen hands pictures over up to a refresh early or late, and TAWC's drawing takes 7 to 12 ms on the slow clocks a film leaves the CPU at. The times lie halfway between two refreshes as Android plans them (`VsyncEvent::shown_ns`, API 33): their distance to the ticks differs from start to start, and with 1.7 ms to spare instead of 4.2 pictures flipped to the next refresh. Only while nothing else large moves, save a few pictures more for subtitles or a progress bar (`Speed::film_ns`).
  - The film's clock is its sound's, and that jumped: [audio.md](audio.md) "The film's clock".

  Lenovo tablet, Zen, 24 fps H.264 1280x640, the share of pictures that stay exactly 5 refreshes: 0% before (92% one off, 1 to 2 per second worse), 75% with every refresh, 95 to 97% with all of it. A real film in Jellyfin's web app, full screen: 0% before, now 90 to 97% on the beat, 3 late ones in 45 s (it draws 3 to 4 more pictures a second that aren't the film's, so gaps alone say less). Jellyfin's Android app (ExoPlayer, hardware decoder): 58%, the rest one off. The whole tablet is 37% busy as before, the Android app 26%.

  Not in full screen it is 76 to 80%, the rest one refresh off, and nothing here can change that: status bar, taskbar and caption make six layers, for which this tablet's display hardware composes into memory first (`dumpsys SurfaceFlinger`, "Using decouple mode: true"), a refresh or two later than planned. Measure films in full screen.
- reports `Display.getRefreshRate()` (`nativeSetOutputRefreshRate`) then and on every `DisplayListener.onDisplayChanged` while the Activity is resumed (since 1.55.2; before, programs were told the 24 Hz of the S23's still home screen once TAWC was left, and that was persisted). That is the rate the app actually gets, after user caps (Smooth display off sets `peak_refresh_rate=60`) and per-uid frame-rate overrides.
- persists it in `Settings.outputRefreshMhz`; `CompositorService` pushes
  that on start so a client's first `wl_output.mode` is already right. A
  service can't read display modes itself (`DisplayManager.getDisplay()`
  is null for non-visual contexts on Android 12+).

`AChoreographer_registerRefreshRateCallback` is deliberately not used: it
reports the display mode, not the per-app override, so it would fight
the Activity's value.

## SHM Buffer Support

SHM buffers (`wl_shm`) are supported alongside the AHB path. SHM matters even for
GPU-accelerated clients because cursor themes, toolkit subsurfaces/popups (GTK3/4), and
EGL fallback paths all use `wl_shm`.

**Magenta tint:** SHM surfaces are rendered with a distinct magenta tint via a custom
`GlesTexProgram` shader. This is intentional -- it makes it visually obvious when a client
falls back to SHM instead of using hardware-accelerated AHB buffers.

The render wrapper detects SHM buffers from Smithay's `buffer_type` metadata
and applies TAWC's magenta shader policy. AHB buffers are detected from
`WleglBufferData` attached to the `wl_buffer`.

## Alpha and Opaque Regions

What a window declares opaque (`wl_surface.set_opaque_region`) hides everything under it: `render.rs` (`draw_elements`) goes front to back, draws neither windows nor the background there, and draws the opaque part itself without blending. Zen declares its whole window opaque, so a whole frame of it is one layer of pixels instead of two (since 1.54.0; before, the background was filled first and everything was blended). The rest of an RGBA buffer is drawn with its sampled alpha. A program that declares a region opaque and leaves alpha below 1 there shows black instead of the background, which the protocol allows. Buffers without an alpha channel (`RGBX_8888`, `RGB_888`, `RGB_565`) and X11 windows of depth 24 are opaque as a whole.

## Verified clients

- `weston-simple-egl` (AHB)
- `gtk3-widget-factory` (AHB + SHM popups)
- Firefox / WebRender (AHB)
- `gtk4-demo` / `gtk4-widget-factory` 4.22.2 on Void (AHB, no magenta tint;
  manually tested 2026-04-20 and re-verified 2026-05-04)

### Output scale advertisement

We advertise all scale paths clients commonly need:

- `wp_fractional_scale_manager_v1`: the authoritative scale for modern
  clients. Smithay sends `preferred_scale` as `round(scale * 120)`.
- `wp_viewporter`: required with fractional scale because clients usually
  render at physical resolution and set a logical `set_destination`.
- `wl_compositor` v6 `wl_surface.preferred_buffer_scale`: integer fallback,
  rounded up from the fractional scale.
- `wl_output.scale`: integer fallback, also rounded up by Smithay's
  `Scale::Fractional`.
- `xdg-output`: reports the logical output size derived from the fractional
  output scale.

The single `wl_output` advertises the scale of the host in front (`advertised_scale`); each surface gets its own window's (`send_surface_scale`, sent again when its window gets a host). A runtime change goes through `apply_output_scale` (app-wide: the Settings slider and the `set-output-scale` broker action, 0.5x..4.0x in steps of 0.25x) or `SurfaceEvent::SurfaceChanged` (one window): update the hosts, the output with `Scale::Fractional`, Xwayland's scale, `send_surface_scale` for the live surfaces concerned, then reconfigure toplevels.

### GTK 4 renderer (Vulkan by default)

GTK 4.16+ draws with Vulkan when it finds it, which under the libhybris backend is libhybris's Vulkan WSI (`vulkanplatform_wayland.so`); we leave that default alone. GTK 4 apps used to crash there on a Mali-G77 tablet (Lenovo Tab P11 Pro Gen 2): Files after about 48 s of fling-scrolling, other apps on a popover. The cause was ours, not Mali's or GTK's: every `vkCreateWaylandSurfaceKHR` (one per toplevel and per popup) makes its own registry and waited for `android_wlegl` with `while (ret == 0 && !wlegl) dispatch`. A dispatch returns the number of events it handled, so when the globals arrived over more than one read (a busy client) the loop ended before the bind, the window got a NULL `android_wlegl`, and its first present died in `wl_proxy_create_wrapper(NULL)`. The loops (Vulkan and EGL platforms) now wait for the bind itself. `GSK_RENDERER=gl` also avoids the crash but is slower: GTK's GL renderer costs about 7 ms more main-thread time per frame than its Vulkan one in a Files list (about 33 against 40 new frames per second in the same fling replay), so it is not set. Handing the GPU fence to the compositor from the Vulkan platform (as the EGL one does) was tried and measured no gain in Files, whose frames are limited by GTK's own list layout; the Vulkan platform still binds `android_wlegl` v2 and waits for the fence in the client. Measurements: [performance.md](performance.md).

A second fault on the same path: any resize after the first frame (the keyboard opening, once GTK 4 apps could raise it) froze the app for good. Android's `vkCreateSwapchainKHR` on a surface that already had a swapchain calls `native_window_api_disconnect` + `connect`, expects the queue to forget its buffers, and then dequeues a full set; libhybris ignored the disconnect, so the buffer the compositor still showed stayed in the list and the last dequeue waited for a release that could not come (main thread in `ppoll` on one fd, no commit after `ack_configure`). `BaseNativeWindow::apiDisconnect()` now exists and the Vulkan `WaylandNativeWindow` drops every buffer in it; one the compositor holds keeps its `wl_buffer` until `releaseBuffer`. The EGL platform keeps the no-op.

### GTK4 minimum version

**GTK4 must be ≥ 4.22 on libhybris/Adreno.** Even with the proper scale
signal, GTK4 4.18.x's GpuRenderer has an unrelated regression that
produces blank windows (background fills, no widget content or text) when
committing AHB buffers via `android_wlegl`. The same path works on GTK4 ≥
4.22.2. Symptom on 4.18: every GTK4 app renders an off-white window with
at most a faint headerbar strip; cairo fallback (`GSK_RENDERER=cairo`)
renders correctly via SHM. GTK3 and non-GTK GLES/Vulkan clients are
unaffected.

The bug exists across all `GSK_RENDERER` flavours (`gl|ngl|vulkan`) and
isn't fixable via `GSK_GPU_DISABLE` flags or any compositor-side change —
it's in GTK4 4.18's GpuRenderer interaction with libhybris-wrapped Adreno
EGL, fixed upstream by GTK4 4.22. (Confirmed via `WAYLAND_DEBUG=client`:
post-fix, GTK 4.18 sends the same physical-sized buffer as 4.22 and wraps
it identically, so the visible breakage lives entirely inside the client's
own GpuRenderer pixel writes.)

In practice: **Manjaro ARM ships gtk4 1:4.18.6-1 in arm-testing as of
2026-05-04 — too old.** Void aarch64 ships gtk4-4.22.2_1 — works. The
fix is to update the Manjaro arm-testing channel; until then GTK4 apps on
Manjaro fall back to cairo with the magenta tint (or just won't render).

### SELinux and Memfd Sharing

Chroot processes run in the `magisk` SELinux context. By default, their memfds
get label `u:object_r:tmpfs:s0`, which the compositor (`untrusted_app`) can't
access. `ChrootMounter`'s mount script applies a `magiskpolicy` type_transition
rule so that magisk-created memfds automatically get `appdomain_tmpfs:s0`
instead — the same label that normal Android app memfds receive.

**Without root:** Run client processes as the same app/UID. Their memfds natively get
`appdomain_tmpfs` label.
