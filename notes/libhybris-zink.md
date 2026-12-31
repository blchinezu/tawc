# libhybris + Zink backend

**Status:** implemented as the `LIBHYBRIS_ZINK` graphics backend (`libhybris-zink` wire key) and, since 2026-12-19, the per-program route behind a program's "libhybris+zink (unstable)" Graphics choice (1.38.0; before that the non-Chromium half of the "GPU (trial)" checkbox, [gpu-programs.md](gpu-programs.md)). Never a default. Chromium-family apps no longer use Zink: on the S23 Zink sometimes reads render-to-texture results back as zeros, which Chromium shows as garbage while scrolling; they take ANGLE on Vulkan instead (gpu-programs.md). Zink needs Vulkan 1.3 (`VK_KHR_dynamic_rendering` and friends, see "Device gate"); the Vulkan 1.1 Adreno phones of May 2026 fail there. misiku's fork (2026-12-04 to 12-08, OnePlus Pad 2, Adreno 830, Vulkan 1.3.284) got windowed GL working on Wayland and X11 and GPU-composited Chromium and VS Code over X11; their Mesa patches, env, Mesa build changes, launcher flags and compositor fence wait are ported here, adapted, and the libhybris side is pending ("EGL on X11"). Not yet run on our devices. The integration test `tests/integration/tests/libhybris_zink.rs::test_eglinfo_reports_zink_renderer` is the tripwire.

Hands the chroot the distro's own libglvnd-fronted libGL/libGLES, with
**our patched Mesa** (`deps/mesa-patches/mesa/06-tawc-zink-nokms.patch`)
shadowed in front via `LD_LIBRARY_PATH=/usr/lib/mesa-zink/`. Mesa picks
**Zink** as the only Gallium driver, and Zink dlopens libhybris's
`libvulkan.so.1` (via a sibling shim at `/usr/lib/hybris-vulkan-only/`)
to drive GL → SPIR-V → Vulkan → libhybris-Vulkan-WSI → AHB present.
The existing `Hybris` backend stays untouched as the GLES fast path.

## Why

`Hybris` is GLES-only; desktop-GL apps (kitty, alacritty, supertuxkart,
anything with `#version 140` shaders) fail to render. The `gl-shims/`
trick papers over linkage but can't make a GLES driver run desktop-GL
shaders. A retired plan (`desktop-gl-dispatch.md`, deleted 2026-07-06;
see "Relationship to the retired dispatcher plan" below) proposed a
per-context dispatcher in libhybris's libEGL — ~1k LOC of new C with a
long bug tail.

Zink translates desktop GL *and* GLES to Vulkan inside Mesa. If we
route that Vulkan back through libhybris-vulkan (which already works
end-to-end for native Vulkan apps), we get desktop GL with no new C
code — only a tiny Mesa patch + config. The cost is GLES regression:
GLES apps go through Zink instead of straight libhybris GLES, which is
single-digit % overhead on most workloads. That's the whole tradeoff.

## Stack

```
GL/GLES app
  └─ libGL.so.1 / libEGL.so.1 / libGLESv2.so.2  →  distro libglvnd-fronted
       └─ libEGL_mesa.so.0                       →  /usr/lib/mesa-zink/  (our patched Mesa)
            └─ Gallium → Zink → SPIR-V
                 └─ libvulkan.so.1               →  /usr/lib/hybris-vulkan-only/  (symlink → libhybris)
                      └─ libhybris's libvulkan
                           └─ android_dlopen → Adreno Vulkan
                                └─ vkQueuePresentKHR → libhybris WSI
                                     → android_wlegl AHB → wl_surface.attach
```

**No DRM, no dmabuf anywhere.** Mesa's normal GL Wayland WSI (which
wants dmabuf) is sidestepped via Mesa's **Kopper** path: `eglSwapBuffers`
becomes `vkQueuePresentKHR` on a libhybris-vulkan swapchain, so
libhybris's existing AHB-based WSI does presentation. Same WSI native
Vulkan apps use today.

## Mesa patches

In `deps/mesa-patches/mesa/`, all only active on our Zink paths (Kopper, `Options.Zink`, or a `TAWC_ZINK_*` variable):

- `06-tawc-zink-nokms.patch` (`platform_wayland.c`, `dri_screen.c`): when the DRM init fails (always: no `/dev/dri/` for the app uid) and `Options.Zink` is set (`MESA_LOADER_DRIVER_OVERRIDE=zink`), call the swrast init with `fd_render_gpu = -1`, whose Kopper branch runs Zink without DRM; stock `eglapi.c` would reset `Options.Zink` and land on llvmpipe. That init then selects the software EGLDevice (without it release builds fail with "DRI2: failed to setup EGLDevice", silently, since the assert and Zink's diagnostics are compiled out). Under `TAWC_ZINK_RGBA_WINDOW` Mesa also exposes RGBA-ordered configs and gives only RGBA8888 ones `EGL_WINDOW_BIT`: the vendor WSI allocates every swapchain AHB as RGBA_8888 (its surface format list has no BGRA), and Zink's default B8G8R8A8 swapchain over such buffers hung the Adreno 830 after a few presents (`VK_ERROR_DEVICE_LOST`, KGSL "GPU hang detected").
- `07-tawc-zink-x11-rgba.patch` (`platform_x11.c`): the same RGBA/RGBX-only window configs on the X11 Kopper path (BGRA configs are skipped, not demoted, because config merging ignores channel order), no `EGL_PIXMAP_BIT` (Kopper pixmaps need DRI3), and the loader screen resources initialised without DRI3.
- `08-tawc-zink-surfaceless-nokms.patch` (`platform_surfaceless.c`, `eglapi.c`): the surfaceless platform falls back to the Zink/Kopper software device when `Options.Zink` is set, and under `TAWC_ZINK_SURFACELESS_GBM` an `EGL_PLATFORM_GBM_MESA` request with a NULL display (Chromium's Wayland GPU process) is taken as surfaceless.
- `09-tawc-zink-x11-no-partial.patch` (`platform_x11.c`): no `EGL_EXT_buffer_age`, `EGL_EXT_swap_buffers_with_damage` or `EGL_KHR_partial_update` on the X11 Kopper path. The ANativeWindow swapchain behind TAWC-DRI keeps nothing between presents, and Chromium's partial redraws left white streaks while scrolling (the Kopper twin of libhybris's `NATIVE_WINDOW_BUFFER_AGE=0`).
- `10-tawc-zink-present-opaque.patch` (`platform_wayland.c`): skip the opaque-format check for `EGL_PRESENT_OPAQUE_EXT` on the Kopper path. SDL2 sets it on every Wayland window, and the check wants an XBGR8888 `wl_shm` format tawc doesn't offer, so SDL2 windows failed with `EGL_BAD_MATCH` (SuperTuxKart).

Everything else Zink needs without `/dev/dri/` is upstream: `kopper_init_screen` to `pipe_loader_vk_probe_dri` to `zink_create_screen` handles `screen->fd == -1`. Mesa is pinned at 25.3.6; a bump means rebasing all five against platform files that change every few releases.

## What ships

- Our patched Mesa stack, cross-built by `scripts/build-mesa-gfxstream.sh`:
  - `libEGL_mesa.so.0` (the patched EGL vendor lib)
  - `libgallium-<ver>.so` (with Zink baked in)
  - `libgbm.so.1` (libEGL_mesa NEEDs it; never actually exercised on
    the Kopper path)
  - soname symlinks for all three
- Tarred into `assets/mesa-zink/<abi>/mesa-zink.tar` by Gradle's
  `packMesaZink<Abi>`, extracted to `<filesDir>/mesa-zink/` by
  `CompositorService.ensureMesaZinkExtracted`, exposed in each rootfs at
  `/usr/lib/mesa-zink/` — RO bind under tawcroot, `MesaZinkInstallProvider`
  copy under proot/chroot (notes/installation.md "Copy vs bind"). Only where
  `ZinkGpu.supported`; elsewhere the 23 MB an older version extracted are deleted.
- Mesa-with-Zink at runtime: distro Mesa is what's already in `/usr/lib/`,
  ours layers on top via `LD_LIBRARY_PATH`.

Always shipped alongside libhybris and gfxstream-vk: same logic as the
gfxstream provider — toggling `GraphicsBackend` is an env change, not a
manifest change. Free under tawcroot (one bind of the shared extract);
~20 MB per rootfs under proot/chroot, which copy.

## Build-time flag

`-PtawcGraphics=libhybris,gfxstream,cpu` (i.e. omit `libhybris-zink`)
disables this backend at build time. Effect:

- `scripts/build-mesa-gfxstream.sh` skips the Mesa-Zink configure +
  ninja step (still builds the gfxstream-vk Vulkan ICD). Saves the
  bulk of the Mesa cross-build (~3-5 min on a cold `scripts/build-app.sh`).
- Gradle's `packMesaZink<Abi>` becomes a `Delete` task that wipes the
  `app/src/main/assets/mesa-zink/<abi>/` dir — so flipping the flag
  back and forth doesn't leave a stale tarball in the source tree.
- `BuildConfig.GRAPHICS_LIBHYBRIS_ZINK_ENABLED = false`. Read at
  runtime by `me.phie.tawc.install.EnabledGraphicsBackends`. The
  Settings UI iterates `EnabledGraphicsBackends.enabled` (filtered
  view of `GraphicsBackend.entries`), so `LIBHYBRIS_ZINK` simply
  doesn't appear. `MesaZinkInstallProvider.entries()` short-circuits
  to an empty list (no install attempt, no misleading "asset missing"
  log line on every startup). `Settings.fromKeyOrDefault` falls back
  to `GraphicsBackend.DEFAULT` for any persisted pref that resolves
  to a disabled backend, so an APK downgrade from
  zink-enabled → zink-disabled doesn't strand the user on a backend
  that no longer exists.

Default (`-PtawcGraphics` unset) ships all four backends. The other
three (`libhybris`, `gfxstream`, `cpu`) always compile in regardless
of the flag — their footprint is negligible and the gate just hides
them from the Settings picker when they're omitted from the list.

## Env (`RootfsEnv.LIBHYBRIS_ZINK`)

- `LD_LIBRARY_PATH=/usr/lib/mesa-zink:/usr/lib/hybris-vulkan-only` —
  ours wins over distro Mesa AND libhybris's libEGL/libGLES.
- `MESA_LOADER_DRIVER_OVERRIDE=zink` — flips `Options.Zink=true` in
  Mesa's EGL init.
- `__EGL_VENDOR_LIBRARY_FILENAMES=/usr/share/glvnd/egl_vendor.d/50_mesa.json`
  — libhybris's `00_libhybris.json` vendor JSON would otherwise win
  libglvnd's lex-order scan and route libEGL to libhybris's GLES-only
  libEGL, bypassing Zink. Pin Mesa as the only vendor.
- `TAWC_ZINK_RGBA_WINDOW=1`: RGBA-ordered window configs (patches 06, 07, 10).
- `LIBGL_KOPPER_DRI2=1`: X11 EGL goes Kopper-Zink without the DRI3 and render-node probes. Harmless on Wayland.
- `TAWC_ZINK_SURFACELESS_GBM=1`: GBM with a NULL display becomes surfaceless (patch 08).
- `HYBRIS_VULKANPLATFORM=x11`: not in `RootfsEnv`; the launcher exports it for opted-in programs when libhybris ships `vulkanplatform_x11.so` ("EGL on X11").
- No `HYBRIS_EGLPLATFORM` / `GDK_GL` — libhybris's libEGL never gets
  loaded on this path, and Zink supports desktop GL so GDK doesn't
  need pinning to GLES.

## EGL on X11 (Kopper)

X11 EGL takes the same Zink stack with another WSI: Mesa X11 EGL, Kopper, libhybris `vkCreateXcbSurfaceKHR`, `X11NativeWindow`, TAWC-DRI, Xwayland, `android_wlegl`. No GLX (our Xwayland has none), no DRI3, no `/dev/dri/`. Mesa-Zink is configured with `-Dplatforms=x11,wayland -Degl-native-platform=x11 -Dxlib-lease=disabled`: X11 first so `eglGetDisplay(Display*)` from stock X11 clients isn't taken for Wayland (Wayland displays are still told apart by pointer, and `EGL_DEFAULT_DISPLAY` now means X11). It links libX11, libxcb, the xcb DRI3/Present/Sync/RandR/XFixes/SHM libs and libxshmfence, copied from the Arch prod sysroot for the link (notes/building.md "Mesa-Zink").

The Vulkan half needs XCB surfaces in libhybris, which our pinned fork lacks (its stubs return `VK_ERROR_EXTENSION_NOT_PRESENT`). misiku's libhybris (6ba9f64, ad6b124, 7bfad78) adds them through the TAWC-DRI `X11NativeWindow` the EGL X11 plugin already uses; our port builds them into a second plugin, `vulkanplatform_x11.so`, chosen by `HYBRIS_VULKANPLATFORM=x11`, so the default `vulkanplatform_wayland.so` keeps its extension list and DT_NEEDED set. Until that is in the fork, X11 Zink windows can't be created and the launcher keeps Chromium on Wayland. misiku's other libhybris changes aren't needed: the android_wlegl wait (54ae9ce) is our e9be7f6, `TAWC_VK_TRACE` and the `vkGetDeviceProcAddr` self-return (1e46a8f) only mattered for vkcube (Zink takes `vkGetDeviceProcAddr` by `dlsym`, which is already the wrapping one), and the bounded frame wait (7c7a8da) would change every Vulkan app.

## Chromium-family apps

misiku's results (Adreno 830, Chromium 156, VS Code):

- X11 ozone with ANGLE on Mesa EGL (`--use-gl=angle --use-angle=gl-egl`) is the only path with GPU compositing: CDP reports `gl=egl-angle, angle=opengl`, renderer `ANGLE (Mesa, zink Vulkan 1.3(Adreno 830 ...))`, `gpu_compositing` and `webgl` enabled, and the X11 window presents AHBs.
- Wayland ozone gets a GPU process through patch 08 (GPU raster, WebGL with readback), but composites in software over `wl_shm`: Wayland window buffers would need GBM/dmabuf.
- `--disable-gpu-rasterization`: Zink's GPU raster corrupted tiles on periodic repaints (Bing's homepage alternated every 0.5 s with stretched UI glyphs). CPU raster with GPU compositing was clean; partial-raster, raster-thread, in-process-GPU, OOP-R, glthread and `ZINK_DEBUG` variations all still corrupted.
- Electron ships the Khronos loader as `libvulkan.so.1` next to its binary (no ICDs); it wins Zink's `dlopen` (RPATH, or already loaded by soname) and fails with `VK_ERROR_INCOMPATIBLE_DRIVER`. Preloading libhybris's `libvulkan.so.1` fixes it.
- `--touch-events=enabled`: VS Code's Monaco only scrolls by touch with Blink's touch API on. `--disable-high-precision-scrolling` on X11: Chromium's XInput2 smooth scrolling gives no wheel events under Xwayland.
- Left over: VS Code took 5 to 8 s to start and showed a 1 s artifact on file switches from GPU layer initialisation.

Our tree doesn't scale X11 windows with the GUI scale (misiku's Xwayland client scale, forks review item 3, is a separate port), so X11 Chromium probably renders at logical size and is scaled up, with soft text. `--force-device-scale-factor` can't help there.

Idle cost, against the parked in-process libhybris route (issues/chromium-gpu-process-gl-init-fails.md, 21 to 52% of a core on a still page): that loop was `GLSurfaceWayland` NAKing swaps of unconfigured windows and re-damaging the root, plus no throttling of hidden windows. X11 ozone doesn't use `GLSurfaceWayland`, so the first cause should be gone. Chromium still doesn't throttle hidden X11 windows; TAWC-DRI holds a hidden client to its 500 ms release timeout (notes/xwayland.md, frame pacing). Xwayland, Zink's threads and the preloaded libhybris are new costs. Unmeasured.

## Per-program opt-in

Superseded for Chromium-family apps by [gpu-programs.md](gpu-programs.md) (`GpuRoute.CHROMIUM_VULKAN`); `ZINK_CHROMIUM_FLAGS` and the `LD_PRELOAD` are gone. The rest below still describes `GpuRoute.ZINK`.

A program's "Graphics driver" has "libhybris+zink (unstable)" (the entry's `graphics` key `libhybris-zink`; before 1.38.0 the `zinkGpu` checkbox, read as that choice), never a default. It is hidden where `ZinkGpu.supported` is false: the APK lacks `libhybris-zink`, or `android.hardware.vulkan.version` is below 1.3.0 (Settings' global list hides it there too unless it is the current pick). A stored choice that can't run is still listed.

At launch `EntryLauncher.zinkFor` (in `launchGui` and `passLink`, so the debug broker's `launcher-launch` gets it too) applies it only when the entry has no other graphics override, the APK and device support it, and the distro has its own Mesa EGL (`/usr/share/glvnd/egl_vendor.d/50_mesa.json`); otherwise the program starts exactly as before, with one logcat warning. When it applies, that spawn runs on `LIBHYBRIS_ZINK`; `guiCommand` exports `HYBRIS_VULKANPLATFORM=x11` when `/usr/lib/hybris/libhybris/vulkanplatform_x11.so` exists; and Chromium-family apps (the `chrome_100_percent.pak` probe) get `ZINK_CHROMIUM_FLAGS` (`--use-gl=angle --use-angle=gl-egl --touch-events=enabled --disable-gpu-rasterization`), `LD_PRELOAD` of libhybris's `libvulkan.so.1` when a bundled `libvulkan.so.1` sits next to the real binary or in `/usr/lib/<name>/`, and, with the X11 plugin and no ozone flag in Exec, `--ozone-platform=x11 --disable-high-precision-scrolling`. The preload is narrower than misiku's (always): its constructor `android_dlopen`s the system Vulkan in every exec'd process. Other programs simply run on the Zink backend, desktop GL included. The first such launch also turns on the compositor fence wait.

## Compositor fence wait

`wl_buffer.release` goes out at the replacing commit, and `render_frame` used to drop the frame's fence, so a client could get a buffer back while the GPU still sampled it; misiku saw this corrupt Chromium and VS Code on X11. With `render::WAIT_FRAME_FENCE`, `render_frame` waits on the frame's `SyncPoint` after the swap, so releases, sent from later dispatches, follow the GPU's reads. The wait costs the compositor thread each frame's GPU time, so it is off until the first Zink launch (`NativeBridge.nativeSetWaitFrameFence`) and then stays on for the app process. The race applies to every AHB client; nothing has shown it outside Zink yet.

## Guest requirements

The distro's own Mesa EGL: glvnd's `libEGL.so.1` and `50_mesa.json` (Debian `libegl1 libegl-mesa0`, Arch `mesa`). Their dependencies also bring the X11 libs our `libEGL_mesa.so.0` links. misiku added those libs to every distro's base package set instead; we don't, so other installs stay as they are.

## Device gate

Zink in Mesa 25.3.6 refuses a device without `VK_KHR_maintenance1`, `create_renderpass2`, `imageless_framebuffer`, `dynamic_rendering`, `descriptor_update_template` and timeline semaphores. Vulkan 1.3 has them all, so `ZinkGpu` checks `android.hardware.vulkan.version` >= 1.3.0 (4206592); a 1.1 driver exposing them as extensions would be refused by that check. misiku did nothing about the gate beyond relabelling the backend "requires Vulkan 1.3" and keeping the tests `#[ignore]`d; they had a 1.3 device.

- Galaxy S23 Ultra (Adreno 740, Android 16): passes, `zink Vulkan 1.3(Adreno (TM) 740 (QUALCOMM_PROPRIETARY))`, OpenGL 3.2 compatibility (2026-12-25). Neverball crashes there right after its window opens ([issue](../issues/zink-neverball-adreno-740.md)).
- Lenovo Tab P11 Pro Gen 2 (Mali-G77, Android 14): version unknown here; `adb shell pm list features | grep vulkan.version` tells (4206592 or more is 1.3). Below that the option stays hidden. Zink on Mali's blob has not been tried, and the RGBA findings are from Adreno.

## Release builds

`scripts/build-release-apk.sh` still defaults to `libhybris,cpu`, so upstream's release APKs don't ship Mesa-Zink and the option stays hidden there. This fork's releases (`scripts/docker/build-apk.sh --release`) do. Before a Zink build is handed out, Mesa needs a license entry (misiku 29a95c4f adds `deps/mesa` to `scripts/gen-third-party-licenses.sh` and a guard to a release APK check script of its own), `scripts/fetch-release-deps.sh` must fetch `mesa`, and the F-Droid recipe's `-PtawcGraphics` must match.

## Device findings (12 May 2026)

Since then misiku ran the path on an Adreno 830 with Vulkan 1.3.284 ("Mesa patches" has what it took).

Tested on the two physical Adreno devices we have access to. Both fail
at the same gate.

| Device | OS | GPU | Vulkan apiVersion | driverVersion |
|---|---|---|---|---|
| OnePlus 9 | Android 14 | Adreno 660v2 | **1.1.128** | 0.530.0 |
| Pixel 4a | Android 16 | Adreno 618 | **1.1.128** | 0.490.0 |

Trace from the OnePlus (via temporary `fprintf(stderr, …)` prints):

```
init_wayland: try DRM (Zink=1)
dri2_create_screen: type=KOPPER fd=-1 driver=zink kopper=1 ...
zink: dlopen libvulkan.so.1 OK
zink: vk_GetInstanceProcAddr=0x… (libhybris)
zink: zink_create_instance returned 0x…              ← instance OK
zink: pdev=0x… type=1 (IntegratedGpu = Adreno 660)   ← physical device OK
zink: getting physical device info
ZINK: VK_KHR_dynamic_rendering required!             ← BLOCKED
zink: failed to detect features
dri2_create_screen: driCreateNewScreen3 returned NULL
init_wayland: swrast returned 0
```

Vulkan instance creates fine, Adreno is picked as the physical device,
and Zink rejects it for missing `VK_KHR_dynamic_rendering` — a
Vulkan 1.3 promotion. Android updates don't refresh GPU userspace
drivers (those are baked into the vendor partition at launch); Adreno
Vulkan 1.3 didn't really land until Pixel 8 / Snapdragon 8 Gen 2 era.

So:

- On Vulkan ≥ 1.3 Adreno (newer Pixel 8+, recent Snapdragon flagships,
  presumably newer Tensor Pixels): **this path should work as designed.**
  Untested for lack of hardware.
- On Vulkan 1.1/1.2 Adreno (every device we have): Zink declines to
  init. Mesa's silent llvmpipe fallback is gated by our env (we don't
  build llvmpipe into the staged Mesa-Zink tree, so the swrast
  fallback also fails). `eglInitialize` returns FALSE — GL apps fail
  to init at all, which is louder than llvmpipe but still a fail.

## Verification (when it works)

1. `vulkaninfo --summary` from a `LibhybrisZink` spawn — reports Adreno,
   apiVersion ≥ 1.3.
2. `eglinfo -B` — `OpenGL ES profile renderer:` mentions "Zink" and
   "Adreno". **If it says "llvmpipe", Zink failed to init.** Caught by
   `test_eglinfo_reports_zink_renderer`.
3. GTK4 demo renders correctly — GL via Zink, AHB on present.
4. Firefox launches with WebGL — realistic browser path.
5. kitty / alacritty / glxgears — desktop-GL apps the dispatcher plan
   was trying to enable.

## Selection in tests

Per-spawn via the broker `GRAPHICS` header:
`tawc-exec --in-rootfs <id> --graphics libhybris-zink …` or
`RootfsProcess::spawn_with(..., GraphicsBackend::LibhybrisZink)`.
`tests/integration/tests/libhybris_zink.rs` is a representative subset
of `libhybris::` rather than a full mirror — vulkaninfo (libhybris still
the Vulkan path), eglinfo (Zink and **not** llvmpipe), GTK4 (real GL
app landing as AHB via libhybris's Vulkan WSI).

## Risks

- **Zink Vulkan feature gap.** Already realised on every device we
  have. Mitigated only by hardware progress. Zink also wants sync2,
  descriptor indexing, etc. — on a 1.3-capable Adreno those likely all
  come along.
- **Mesa Kopper presence.** Kopper is upstream Mesa ≥23 with Zink.
  Our patch lives in 25.3.6 (pinned via `deps/deps.list`); bumping
  Mesa requires rebasing the patch against the new
  `platform_wayland.c` (which has been refactored every few releases).
- **GLES regression on a working device.** When Zink does come up,
  every GLES call goes through Zink → SPIR-V → Vulkan instead of
  direct libhybris GLES. Single-digit % typical, more on draw-call-
  bound workloads. The `LIBHYBRIS` backend stays available for
  fast-path GLES.
- **`gl-shims/` still ships** as part of the `LIBHYBRIS` backend's
  runtime. Only the `LIBHYBRIS_ZINK` branch in `RootfsEnv` excludes
  it from `LD_LIBRARY_PATH`. We delete `gl-shims/` outright only if
  `LIBHYBRIS_ZINK` replaces `LIBHYBRIS` as the default.
- **Possible tawcroot interaction with mesa init.** An observation
  from ~May 2026 (retired dispatcher plan): mesa-rendered kitty
  crashed inside `libtawcroot.so+0x3988` regardless of Zink/llvmpipe,
  suspected tawcroot syscall-handler issue in the mesa init path.
  Unverified since and tawcroot has changed a lot; re-check if kitty
  misbehaves once a Zink-capable device lands.
- **Trial-specific.** The fence wait adds each frame's GPU time to the compositor thread once any Zink program has run. The X11 route puts Xwayland in every frame. The libhybris X11 Vulkan plugin is new code (misiku verified vkcube and Zink on OnePlus only). Mali, and our S23's Adreno 740, are untried. GPU rasterization stays off for Chromium, so raster-heavy pages gain little.

## Relationship to the retired dispatcher plan

The `desktop-gl-dispatch` plan (deleted 2026-07-06, in git history) proposed adding
desktop-GL **without** regressing GLES: a per-context dispatcher inside
libhybris's libEGL routing GLES contexts to today's libhybris code and
desktop-GL contexts to mesa+Zink-on-libhybris-vulkan. Retired because:

- This backend delivers the same capability via config alone, and the
  dispatcher's mesa backend is the same Zink path — it fails the same
  Vulkan 1.3 feature gate on every device we have.
- The desktop-GL gap on Vulkan 1.1 devices is now
  [plans/gl-on-gles-translator.md](../plans/gl-on-gles-translator.md).
- If Zink's GLES overhead ever proves unacceptable on 1.3+ hardware
  (still unmeasured — no capable device), the cheap mitigation is
  per-spawn backend selection (`LIBHYBRIS` for GLES apps, this backend
  for desktop-GL apps), not ~1k LOC of handle-wrapping C.

Durable design facts from the plan, should per-context routing ever
come back:

- EGL's API choice lives on the **context**, not the display — one
  `EGLDisplay` can host GLES and desktop-GL contexts simultaneously.
  Any GLES/GL split must therefore dispatch inside whatever library
  answers `libEGL.so.1`, tagging configs at `eglChooseConfig` and
  propagating the tag to contexts/surfaces. Wrapped handles for
  config/context/surface/image/sync; display shared unwrapped.
- libhybris has an unused glvnd vendor dir (`hybris/egl/glvnd/`).
  Activating it would register libhybris as a proper glvnd vendor and
  replace the `gl-shims/libGL.so.1 → libGLESv2.so.2` symlink and the
  `libgl-shim.c` GLX-NULL stubs.
- When a config request matches both backends, tie-break toward hybris
  — apps often blindly take `configs[0]`.
