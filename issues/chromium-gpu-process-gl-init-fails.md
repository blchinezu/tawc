# Chromium's GPU process fails GL init; falls back to software

Chromium and Electron start under tawcroot with libhybris, but the GPU
process exits during init and they render and composite in software
(OnePlus 9 / Adreno 660, Pixel 9 Pro / Mali-G715; ALARM, Chromium 153;
last seen 2026-10-08). Upstream report: https://github.com/wmww/tawc/issues/1.

    ANGLE Display::initialize error 12289: Failed to get system egl display
    Initialization of all (2) EGL display types failed.
    Exiting GPU process due to errors during initialization

Electron apps survive it now: ChatGPT 26.1002.52244 (arm64 .deb in
ALARM, `--no-sandbox`) fails the GPU process 3x, then renders in
software. With the `cpu` backend (distro Mesa llvmpipe) GPU init is
clean, but that's software too.

## Cause (per upstream source; re-verify on device)

In multi-process mode the GPU process has no wl_display
(`connection_` is null). `GLOzoneEGLWayland::GetNativeDisplay`
(`ui/ozone/platform/wayland/gpu/wayland_surface_factory.cc`) then picks
GBM only if it opened a GBM device (it can't: no `/dev/dri`), else
`EGL_PLATFORM_SURFACELESS_MESA` if advertised, else
`EGL_DEFAULT_DISPLAY`. ANGLE's `FunctionsEGL::getPlatformDisplay`
requires the system EGL to advertise `EGL_EXT_platform_base` and the
matching platform extension; libhybris advertises only the Wayland
ones (`deps/libhybris/hybris/egl/egl.c`, `eglQueryString`), so ANGLE
gets no display. Which platform Chromium 153 actually requests hasn't
been confirmed by tracing.

An earlier LD_LIBRARY_PATH shim that advertised `EGL_KHR_platform_gbm`
and mapped GBM/NULL to `eglGetDisplay(EGL_DEFAULT_DISPLAY)` made GL
init succeed (ANGLE on Adreno 660; rasterization, canvas, WebGL on;
`gpu_compositing` still `disabled_software`). Faking GBM is not the
fix: we can't accept a real `gbm_device`, and notes/xwayland.md already
rejected GBM aliasing. Also note that with `HYBRIS_EGLPLATFORM=wayland`
(RootfsEnv.kt) the default display opens its own Wayland connection
(`waylandws_GetDisplay`), and aborts if it can't.

## Option 1: surfaceless in libhybris

Advertise `EGL_MESA_platform_surfaceless` and back it with the `null`
ws. Fixes GL (GPU rasterization/WebGL) for every Chromium-family app
however launched; compositing stays software (readback to SHM, magenta
tinted). Plan: [plans/libhybris-surfaceless.md](../plans/libhybris-surfaceless.md).

## Option 2: `--in-process-gpu`. Tried end to end 2026-12-16, parked

GPU work then runs in the browser process, which has the real wl_display, and Chromium draws through `GLSurfaceWayland` (a `wl_egl_window`), so frames go AHB → `android_wlegl` like Firefox. It works and scrolls much better, but Chromium itself burns CPU at idle on that path, so it is not shipped. Everything below was measured on the Lenovo Tab P11 Pro Gen 2 (Mali-G77, 120 Hz), Debian sid, Chromium 156.0.8078.149, TAWC 1.20.3, with trial libraries loaded through `HYBRIS_EGLPLATFORM_DIR` and `LD_LIBRARY_PATH`.

What it needs (all in [chromium-in-process-gpu-libhybris.patch](chromium-in-process-gpu-libhybris.patch), against the libhybris fork at tag `tawc-15-Dec-2026-0`; not applied):

- `EGL_EXT_platform_base` in the client extension string. Without it ANGLE stops at once ("Failed to get system egl display"), which is why the 2026-12-15 attempt showed a black window.
- `eglQueryString`, `eglGetConfigAttrib` and `eglSwapBuffersWithDamageKHR` in the `eglGetProcAddress` override table: ANGLE loads every EGL function through `eglGetProcAddress`, so it was getting Android's own, unwrapped ones.
- `EGL_KHR_platform_gbm` advertised, and `eglGetPlatformDisplay(EGL_PLATFORM_GBM_KHR, <non-null>)` taken as the Wayland platform. Traced: Chromium's Wayland build always names the GBM platform to ANGLE and passes its `wl_display` in process (`EGL_DEFAULT_DISPLAY` in the GPU process, which the patch refuses, so default multi-process Chromium behaves exactly as today). The display cannot be checked by its interface pointer: Debian's Chromium links its own libwayland.
- Frame timing: `EGL_ANDROID_get_frame_timestamps` answered by the Wayland window from `wp_presentation` feedback (`NATIVE_WINDOW_GET_COMPOSITOR_TIMING` and friends). Chromium has no vsync source on this path and assumes 60 Hz without it.
- Chromium flags: `--in-process-gpu --disable-features=WaylandPerSurfaceScale,WaylandFractionalScaleV1`. With fractional scale and viewporter offered, Chromium never sends `wl_surface.set_buffer_scale` on this path and the window comes out twice too large.

Results, 42 recorded flings over 100 s on the Wikipedia "Linux" article:

| | frames on screen | on the next refresh | Chromium CPU | TAWC CPU |
|---|---|---|---|---|
| Software (today) | 3,569 | 34% | 89% of a core | 28% |
| GPU, no frame timing (60 Hz) | 3,402 | 10% | 67% | 21% |
| GPU, frame timing from `wp_presentation` (4 runs) | 6,336 to 6,525 | 98% | 92 to 95% | 29 to 31% |

Why it is parked (20 s each, local test pages):

| | software | GPU path |
|---|---|---|
| Static page, visible or hidden, Chromium CPU | 4 to 5% of a core | 21% (52% after a scrolling session) |
| Animated page, hidden, Chromium CPU | 7% | 171%, plus TAWC 26% |

Both are Chromium's own behaviour on the `GLSurfaceWayland` path (read at tag 156.0.8078.158 and on main), not ours:

- `GLSurfaceWayland::SwapBuffers` returns `SWAP_NAK_RECREATE_BUFFERS` before touching EGL whenever the window has no configured xdg role, and `Display::DidReceiveSwapBuffersAck` re-damages the root on every such NAK. A widget that exists but is not shown (the omnibox popup created at startup, the status bubble after it hides) therefore redraws an empty frame on every BeginFrame for good. No flag stops it and nothing in EGL or the compositor is involved (no Wayland traffic at all during the loop).
- Nothing throttles a hidden window: this path bypasses `WaylandFrameManager` (no frame callbacks), and at 156 the `suspended` state TAWC sends only reaches an off-by-default feature (`kWaylandExternalBeginFrameSource`). Main has `kWaylandWindowOcclusion`, on by default; untested here.

Also seen: with stock libhybris, `--in-process-gpu` leaves Chromium spinning at about 210% of a core retrying GL init (the patch removes that). Default multi-process Chromium with the patched library was unchanged: GPU process exits as today, software drawing, 3,715 frames on the flings, 5% idle.

Worth another look when Chromium acks instead of NAKs an unconfigured `GLSurfaceWayland` swap (main already does the equivalent in `WaylandFrameManager::ShouldAckSwapWithoutCommit`), or if a libhybris-side throttle for unshown windows is wanted for the second problem.

A crash found on the way is fixed separately in the fork (window teardown, see `deps/libhybris/TAWC_FORK.md`).

`zwp_linux_dmabuf_v1` is not an option: stock drivers can't import
dmabufs (notes/gpu-strategy.md).

## Option 3: Zink (misiku's route). Ported as a per-program trial 2026-12-19, untested here

ANGLE on Mesa EGL with Zink over libhybris's Vulkan instead of libhybris GLES. X11 ozone gets GPU compositing (the X11 window presents AHBs through TAWC-DRI), Wayland ozone only GPU raster/WebGL. Needs Vulkan 1.3, our Mesa patches 06 to 10 and libhybris XCB surfaces (pending in the fork). Opt in per program with Edit program's "GPU through Zink (trial)". It doesn't use `GLSurfaceWayland`, so the idle loop above shouldn't apply; to be measured. See notes/libhybris-zink.md "Chromium-family apps".

## ANGLE Vulkan (`--use-angle=vulkan`)

Fails with `VK_ERROR_INCOMPATIBLE_DRIVER` (-9) even though `vulkaninfo`
works. Chromium/Electron dlopen their own bundled `libvulkan.so.1`
(e.g. `/usr/lib/chromium/libvulkan.so.1`), not hybris's loader
replacement in `/usr/lib/hybris`, and no ICD manifest exists, so the
bundled Khronos loader finds no drivers. A temp manifest pointing at
`/usr/lib/hybris/libvulkan.so.1` (`VK_DRIVER_FILES=...`, it only exports
`vkGetInstanceProcAddr`) gets past this, but the GPU process then
crashes silently (`exit_code=7`). Not investigated further.

## Other notes

Under X11 (Xwayland) it fails earlier with `Could not load GLX entry
point glXCreateContext` (`GLX is not present` with the cpu backend).
Electron defaults to X11 here; `--ozone-platform=wayland` picks Wayland.

Sandbox: Electron gets `--no-sandbox` from `ELECTRON_DISABLE_SANDBOX=1`
in the guest env; launcher entries for Chromium-family apps get it
appended (notes/launcher.md). Shell launches still need it by hand.
