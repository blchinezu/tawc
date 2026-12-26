# Client-Side WSI: libhybris Wayland EGL Platform

Chroot apps reach the GPU through the stock libhybris Wayland EGL plugin.
Wayland apps set `HYBRIS_EGLPLATFORM=wayland`, libhybris's
`libEGL.so` at `/usr/lib/hybris` is loaded by name, and buffer sharing
goes over the `android_wlegl` Wayland protocol. We carry no custom
client-side EGL code — the only local changes are inside our libhybris
fork. GL shim libraries in `/usr/lib/hybris/gl-shims/` sit in front of
distro libraries to prevent incompatible code paths:
- `libGL.so`, `libGLESv2.so.2`: GLX stubs + GLES forwarding (see below)

## Chroot environment

Set by `RootfsEnv.kt` via a `/usr/bin/env -i KEY=VAL …` wrapper around
the in-rootfs `bash -lc` on every entry — no on-disk profile.d state:

```
WAYLAND_DISPLAY=/usr/share/tawc/wayland-0
XDG_RUNTIME_DIR=/tmp
LD_LIBRARY_PATH=/usr/lib/hybris/gl-shims:/usr/lib/hybris
HYBRIS_EGLPLATFORM=wayland
DISPLAY=:0
SDL_VIDEODRIVER=wayland,x11
GDK_GL=gles:always
```

`/usr/lib/hybris/gl-shims` holds the GL shim libraries — copied into
the rootfs at install time by `TawcInstaller` /
`LibhybrisInstallProvider` from the APK-extracted tree
(`<filesDir>/libhybris/gl-shims/`, generated host-side by
`scripts/build-libhybris.sh`).
`/usr/lib/hybris` is where libhybris's main `.so`s live (libEGL.so,
libGLESv2.so, libGLESv1_CM.so, libvulkan.so.1, plus eglplatform_*.so
and vulkanplatform_*.so plugins under `/usr/lib/hybris/libhybris/`) —
under tawcroot as an RO bind of the APK-extracted tree at
`<filesDir>/libhybris`, under proot/chroot as real files copied from
it. Either way the tree tracks the APK: the bind by construction, the
copies via `TawcInstaller`'s `tawcStamp` refresh on app start. See
`notes/installation.md`'s CONFIGURING stage and "Copy vs bind" for the
design call.

No `HYBRIS_*_DIR` env-var overrides are needed:
`scripts/build-libhybris.sh` runs `--prefix=/usr/lib/hybris
--libdir=/usr/lib/hybris`, so the `PKGLIBDIR` (in
`deps/libhybris/hybris/{egl,vulkan}/ws.c`) and `LINKER_PLUGIN_DIR`
(in `deps/libhybris/hybris/common/hooks.c`) macros baked into the
.so files at autotools build time already point at the right
on-device dirs. libtool also stamps `DT_RUNPATH=/usr/lib/hybris`
into every .so so DT_NEEDED resolution between libhybris's own libs
works without a search-path env var. `LD_LIBRARY_PATH` is still
needed for the by-name `dlopen("libEGL.so")` first-level lookup
(libhybris's libEGL isn't on the default loader search path and
we don't ship `--enable-glvnd`).

We deliberately build libhybris **without** `--enable-glvnd` (see
`scripts/build-libhybris.sh`): the glvnd path drags `libglvnd` in
as a hard runtime dep, which in turn drags `libGLX_mesa.so` — that
can't init without a DRI render node and breaks Firefox's startup
probes. So libhybris installs as plain `libEGL.so`, and putting
`/usr/lib/hybris` on `LD_LIBRARY_PATH` ahead of the system path picks
it up by name.

## Client flow

1. App calls `eglGetDisplay(wl_display)` → loads `/usr/lib/hybris/libEGL.so`
   (libhybris).
2. libhybris loads `libhybris/eglplatform_wayland.so`, binds the
   compositor's `android_wlegl` global, and creates a gralloc-backed
   `wl_egl_window` wrapper.
3. On each frame, libhybris calls `hybris_gralloc_allocate` (our AHB
   backend), renders via the vendor EGL driver, then ships the
   `native_handle_t` over `android_wlegl` (`create_handle` →
   `add_fd…` → `create_buffer`) and attaches the resulting `wl_buffer`.

Triple buffering, vsync-style frame throttling, damage forwarding,
resize, and swap-interval handling all come from upstream libhybris —
we don't reimplement any of it.

## Why GL shims still exist

Without the shims, when an app dlopens `libGL.so` / `libGLESv2.so` by
name, it picks up the distro's libglvnd dispatcher. libglvnd routes
`glX*` calls through `libGLX_mesa.so`, which can't init in this chroot
(no DRI render node). Two real-world consequences observed:

- **Firefox** (`/usr/lib/firefox/glxtest -w`) probes for EGL via
  `dlsym`s on `libGL.so` and never reaches our libhybris libEGL.so
  because Mesa GLX has already failed first; it ForceDisable's
  `Feature::HW_COMPOSITING` and falls back to software WebRender (all
  surfaces become magenta-tinted SHM).
- **GTK / libepoxy** dlsyms `glXGetCurrentContext` on libGLESv2 to
  detect context type, and `abort()`s if the symbol is found in a
  vendor that doesn't actually serve GLX.

The shims (`deps/libhybris-shims/libgl-shim.c`, `deps/libhybris-shims/libglesv2-shim.c`)
compile in `glx-stubs.c`, which exports common versioned `glX*`
entry points that fail softly, plus DT_NEEDED-link to a renamed copy
of libhybris's GLES (`libGLESv2_hybris.so`) so `dlsym(handle,
"glBindTexture")` still resolves through the dependency chain. Built
host-side by `scripts/build-libhybris.sh`; ship as part of the
APK's `libhybris/<abi>.tar` asset, extracted at runtime, and exposed
in the rootfs at `/usr/lib/hybris/gl-shims/` (real file copy via
`TawcInstaller`/`LibhybrisInstallProvider`).

`glx-stubs.c` also exports the four OpenGL 1 functions that Debian's and Arch's `libQt5Gui.so.5` name directly (`glMatrixMode`, `glLoadIdentity`, `glLoadMatrixf`, `glOrtho`), as empty functions; the rest of Qt 5 looks its GL up at run time. Without them a program that binds at load fails to start with `undefined symbol: glMatrixMode` (PyQt5 on Debian; on Arch, built with `-z now`, probably every Qt 5 program). Qt calls them only for the old `QGLWidget` with the fixed pipeline, which can't work on ES anyway. `scripts/build-libhybris.sh` checks that the shim exports them.

If we ever switch back on `--enable-glvnd` in libhybris and arrange
for libglvnd to be present *without* Mesa (or with Mesa neutered),
the shims become unnecessary. Until then they're the lesser evil.

## Qt Quick and other Qt OpenGL

Distros build Qt for desktop GL (`openGLModuleType() == LibGL`), so `QEglConfigChooser` asks `eglChooseConfig` for `EGL_OPENGL_BIT`. Android has no such config: Mali returns 0 of them, Adreno `EGL_BAD_ATTRIBUTE`, and Qt then maps a window that stays blank ("Cannot find EGLConfig, returning null config"). The config request is the only thing wrong: Qt binds the ES API anyway and reads the kind of GL from the config it gets. So libhybris's `eglChooseConfig` answers a process that has `libQt6Gui.so.6` or `libQt5Gui.so.5` loaded with an ES config (since 1.52.0, `TAWC_FORK.md` "Qt programs find an EGLConfig"). Checked on the Lenovo tablet (Mali: Qt 6 and Qt 5 Quick on Wayland and X11, Kalk, Easy Effects, Audacity 4, rotation, keyboard) and, as a prototype, on a OnePlus 9 (Adreno 660, qmlkonsole). Every other process keeps the honest answer: a program that probes for desktop GL and falls back to ES would otherwise fail later, at its context (plans/gl-on-gles-translator.md is about giving those a real one).

To see what Qt decides: `QT_FORCE_STDERR_LOGGING=1 QT_LOGGING_RULES="qt.qpa.wayland*=true;qt.scenegraph.general=true" PROGRAM`.

## libhybris fork: AHB gralloc backend

The fork adds a fourth gralloc backend (version=3) in
`hybris/gralloc/gralloc.c` that routes every call through the public
NDK `AHardwareBuffer_*` API from `libnativewindow.so`. It's preferred
over `GRALLOC_COMPAT`, `GRALLOC1`, and `GRALLOC0` because:

- **Handle layout matches the system mapper.** Allocating via
  `AHardwareBuffer_allocate` produces a `private_handle_t` the device's
  current gralloc mapper (gralloc4 on modern Android) understands, so
  the compositor's `AHardwareBuffer_createFromHandle` accepts it.
  Falling back to gralloc1 produces stale-layout handles that modern
  qdgralloc rejects with `ver(12/12) ints(8/23) fds(1/2)`.
- **Public NDK only.** No dependency on `libui_compat_layer.so`
  (Halium blob) or on matching vendor gralloc quirks per device.
- **No server-side libhybris required.** Compositor-side import uses
  `AHardwareBuffer_createFromHandle` from libnativewindow.so (public),
  not any libhybris code.

Implementation notes:
- Handle↔AHB map is a Mutex-protected linked list. `allocate` inserts,
  `retain` increments a shadow refcount and calls
  `AHardwareBuffer_acquire`, `release` decrements and only calls
  `AHardwareBuffer_release` when the shadow count hits zero.
  Remove-on-zero keeps the map bounded.
- `AHardwareBuffer_Desc.usage` is a u64; gralloc passes i32 usage.
  Lower 32 bits map 1:1 for the common CPU/GPU/COMPOSER bits
  (`USAGE_SW_READ_*`, `HW_TEXTURE`, `HW_RENDER`, `HW_COMPOSER`,
  `PROTECTED`), which covers every current libhybris caller.
- `AHardwareBuffer_format` values equal `HAL_PIXEL_FORMAT_*` for the
  formats clients actually use (RGBA_8888, RGBX_8888, RGB_888,
  RGB_565, RGBA_FP16, RGBA_1010102).
- `hybris_gralloc_import_buffer` returns `-ENOSYS` in AHB mode —
  `AHardwareBuffer_createFromHandle` needs `AHardwareBuffer_Desc`
  (width, height, format, usage, stride) that the `import_buffer`
  signature doesn't carry. Only the server-side-buffer-allocation
  code path in `wayland_window_common.cpp` calls it; we build with
  `--disable-wayland_serverside_buffers` so that path isn't exercised.
- Framebuffer usage (`hybris_gralloc_fbdev_*`) still routes through
  GRALLOC0 because AHB has no framebuffer-device operations. The AHB
  backend refuses to init when `framebuffer=1`.

See `libhybris/TAWC_FORK.md` for the full patch lineage.

## Compositor-side: `android_wlegl` server

`compositor/src/wlegl.rs` implements the server side of
`android_wlegl` (version 3, client-side allocation only: we reject
`get_server_buffer_handle` with BAD_VALUE, and a handle with more than
128 fds).

Flow:
1. `android_wlegl.create_handle(id, num_fds, ints[])` — store fds
   count + ints array as user-data on the new `android_wlegl_handle`
   resource.
2. `android_wlegl_handle.add_fd(fd)` — accumulate `OwnedFd`s.
3. `android_wlegl.create_buffer(id, w, h, stride, format, usage,
   handle)` — pass accumulated (fds, ints, w, h, stride, format,
   usage) to the C helper, which calls
   `AHardwareBuffer_createFromHandle(REGISTER)`. On success
   `mem::forget` the `OwnedFd`s (REGISTER takes ownership), stash the
   `*mut AHardwareBuffer` in `WleglBufferData`, wrap it in Smithay
   `ExternalBufferData`, and attach that as user-data on the new
   `wl_buffer`.

The C helper (`compositor/native/wlegl_import.c`) is ~50 lines:
it builds a `native_handle_t` in-line, runs `createFromHandle(REGISTER)`,
and returns the AHB. On `WleglBufferData::drop` we call
`tawc_wlegl_buffer_release` → `AHardwareBuffer_release`, which closes
the fds and frees the backing gralloc buffer.

Texture import is lazy and goes through Smithay's renderer import path while
Smithay builds `WaylandSurfaceRenderElement`s for mapped desktop windows.
Smithay recognizes TAWC's external buffer, calls
`WleglBufferData::import_gles`, and TAWC runs
`AhbTextureImporter::import_ahb` (`eglGetNativeClientBufferANDROID` →
`eglCreateImageKHR(EGL_NATIVE_BUFFER_ANDROID)` →
`glEGLImageTargetTexture2DOES(GL_TEXTURE_EXTERNAL_OES)`). The texture
is cached on `WleglBufferData` so re-attaches reuse it, and Smithay's
renderer state also gets the dimensions/viewport data needed by
desktop hit testing.

## `wl_buffer.release` for libhybris's pool

libhybris's wayland-egl plugin has a pool of at most three `wl_buffer`s, made as they are needed
(`m_maxBufs` in `WaylandNativeWindow`,
`hybris/platforms/wayland/wayland_window_common.cpp`) and blocks
in `dequeueBuffer` only when all three are outstanding and none has
been released. With three slots plus the per-swap frame callback (swap
interval 1) or `wl_display.sync` (interval 0) pacing the client, one release per commit is enough to keep the pool
from draining.

We therefore rely on Smithay's standard behaviour:
`SurfaceAttributes::merge_into` sends `wl_buffer.release` for the
previous buffer whenever a new one is attached on the next commit
(see `compositor/deps/smithay/src/wayland/compositor/handlers.rs:125`). Our own code
does not emit `wl_buffer.release` anywhere.

This has a correctness benefit as well: because we hold
`current_buffer` until the replacing commit, the AHB backing the
currently-displayed texture is never concurrently rewritten by the
client — the client only learns it's free at the moment we swap to a
different buffer. Releasing earlier (after the first render that
consumed the buffer) used to cause intermittent flicker when any
other surface triggered a re-render before the client's next commit:
the already-released AHB could be mid-write on the client side while
we sampled it again. See the git history around "Remove early-release
flicker race for wlegl buffers" for the prior scheme.

The release at the replacing commit can still arrive while the GPU is reading the old buffer for the frame just swapped, since `render_frame` doesn't wait for its fence. misiku saw that corrupt Zink clients over X11; `render::WAIT_FRAME_FENCE` makes the compositor wait after each swap, and only turns on once a program has been launched on the Zink trial ([libhybris-zink.md](libhybris-zink.md) "Compositor fence wait").

## Buffer age: partial redraws

A program that knows how old the picture in its next buffer is redraws only what changed since. GTK 3 and 4 do so when the display lists `EGL_EXT_buffer_age`; they look for no other name. Firefox and Zen ask by `EGL_KHR_partial_update` and name the region they draw (`eglSetDamageRegionKHR`), which Mali answers by itself, with or without TAWC: they always redrew only what changed there (checked on the tablet with Firefox 162 and Zen 1.28b: age 3, regions set for nearly every picture). A wrong age is worse than none: upstream libhybris's hardcoded `2` made Firefox flicker between old and new pictures.

What it saves, Mousepad (GTK 3) full screen on the tablet, 1.50.5 against 1.50.3's libraries, app CPU per picture, 2026-12-24:

| | whole window | partial |
| --- | --- | --- |
| caret blink | 34 ms | 11 ms |
| letter | 37 ms | 22 ms |
| arrow down | 74 ms | 28 ms |
| page down | 168 ms | 146 ms |

The GPU needs about 1 ms per picture either way.

**Mali** lists `EGL_KHR_partial_update`, not `EGL_EXT_buffer_age`, and never asks the window. By that extension the old picture is only there for programs that also set a damage region: for GTK everything it didn't paint came out empty. So the EGL platform (`eglplatform_wayland.cpp`) lists `EGL_EXT_buffer_age` itself and has the driver keep the picture (`EGL_SWAP_BEHAVIOR` = `EGL_BUFFER_PRESERVED`, age 1) from the first question on, which it answers with 0. A program that sets a damage region is left to the driver's own way for good (`WaylandNativeWindow::AgeMode`).

- **Resizes:** to keep the picture, Mali takes the next buffer inside `eglSwapBuffers`, right after handing over the last one. A resize after that is too late, and the next picture had the old size. When the age is asked and the driver holds a buffer of another size, an extra swap makes it hand that one back; it is never shown, and the answer is 0.
- **No free buffer:** that early dequeue can wait inside the swap. Buffers of a synchronized subsurface (GTK 3's popovers) are released when a later one replaces them, which TAWC did only at the parent's commit, on the same thread: programs got stuck. Fixed in Smithay (below); as a safety net the window takes a fourth buffer after 100 ms. Never seen since.

**Adreno** (S23, 2026-12-25) also lists only `EGL_KHR_partial_update`, so GTK takes the same way there, and has since 1.50.5. It differs in two things:

- **The next buffer is taken late,** only when the picture is asked about or drawn. After a resize it is a new, empty one, and the driver still says age 1. So the window compares its size with that of the last picture (`resizedSincePicture()`, 1.55.2) and answers 0. Before, a program that trusted the age right after a resize would have left black areas; GTK draws a resized window whole anyway.
- **It asks the window for the age** (`NATIVE_WINDOW_BUFFER_AGE`) for programs that set damage regions, Firefox and Zen. The window counts real ages as Android's BufferQueue does. Until 1.55.2 it answered 0, "draw everything", because it wasn't tested there. With real ages (3 nearly always), a small moving part in Zen takes 3% of the GPU instead of 6%, at its lowest clock.

Vulkan windows always answer 0.

**What changed, for TAWC:** the damage a program names when it swaps reaches TAWC as `wl_surface.damage_buffer`, and TAWC redraws only that part of the screen ([rendering.md](rendering.md) "Partial drawing"). Two ways were missing until 1.51.0, and TAWC was told that the whole window changed: `eglSwapBuffersWithDamageKHR` (Firefox, Zen, GTK 4 with GL), which libhybris left to the driver while it handled the `EXT` name, and Vulkan's `VK_KHR_incremental_present`, which libhybris now reads in its own `vkQueuePresentKHR`. Android's Vulkan passes it to the window only outside mailbox mode, the mode GTK 4 uses, since its own queue may skip pictures there.

**Synchronized subsurfaces in TAWC:** Smithay gave each of their commits its own transaction, so every buffer attached before the parent's commit stayed busy until then. In the fork (`src/wayland/compositor/tree.rs`) further commits replace the cached state, which releases the buffer it had. The frame queue (`frame_queue.rs`) leaves these surfaces alone: their pictures apply with the parent's.

**Tests:** `egl-buffer-age` (`tests/apps/`, `test_egl_buffer_age`) redraws only changed cells, resizes in between and reads the result back; `--subsurface` is the case that got stuck. On the tablet GTK 3 and 4 windows were also compared, pixel by pixel, with their own full redraw after random small changes: while resizing, turning, hiding, with the keyboard opening, in split screen, with popovers, menus and dialogs. GTK 3's popovers need a fix of their own: [text-input.md](text-input.md) "Popovers". On the S23 the same was done with 1.55.2's library: `egl-buffer-age` in all modes, GTK 3 (small changes, resizes, turning, hiding, popover, menu, dialog; identical), GTK 4 with `ngl` and `vulkan` (at most 2 of 255 off, in the letters), and Firefox and Zen with a panel that opens and closes under quick taps next to something that always moves, also turned (only the two right pictures ever appeared). `egl-buffer-age` reads the first picture of a new size only within the old one: Adreno's `glReadPixels` gives garbage beyond it until the picture is sent, though it is drawn.

## What this replaces

Prior to migration we carried:
- A custom `libEGL.so` wrapper (`client/tawc-wsi/tawc-egl.c`,
  ~1500 lines) that wrapped `AHardwareBuffer_allocate` into an EGL
  surface backed by FBO-to-AHB textures.
- A custom `tawc_buffer_v1` Wayland protocol + Unix-socket
  side-channel carrying AHBs via
  `AHardwareBuffer_sendHandleToUnixSocket`.

Both are gone. The tiny GL shims (libgl-shim, libglesv2-shim) are
all that's left (`deps/libhybris-shims/libgl-shim.c`, `deps/libhybris-shims/libglesv2-shim.c`,
built as part of `scripts/build-libhybris.sh`).
