# Graphics driver per program

"Graphics driver" on the Display page of a program, its distro or all of TAWC ([levels.md](levels.md)), and on the launch splash's Relaunch. A program's is stored as the entry's `graphics` key (`GraphicsChoice`). Offered are the backends this APK ships with "Vulkan" right after "libhybris" (the one most programs use; 1.40.0, before it Vulkan came first): "libhybris", "Vulkan", "libhybris+zink (unstable)" only where `ZinkGpu.supported`, gfxstream in builds that have it, "CPU". It replaced "Override graphics" and the "GPU (trial)" checkbox in 1.38.0: the checkbox was silently ignored under another override, and Zink existed twice. Every program gets every item, since the Chromium check below can miss (Arch's `code` runs the shared `electron42` through `/usr/bin/code-oss`); Vulkan picked for a program that isn't Chromium-based adds Chromium's flags, which it may refuse.

Default is Vulkan for Chromium-family apps where Vulkan 1.1 runs (`ChromiumVulkan.ON_BY_DEFAULT`: on in 1.36.0, off in 1.37.0 while X11 programs had no on-screen keyboard, on again in 1.38.0), else the distro's or TAWC's driver; Zink is never a default. The old checkbox (`zinkGpu`, 1.33 to 1.37) is read as a choice (`GraphicsChoice.of`: ticked is Vulkan for Chromium-family and libhybris+zink for others, unticked on Chromium-family is the Settings driver) and dropped on the next save. `EntryLauncher.gpuRouteFor` picks a route per launch, `backendFor` the backend:

- **Vulkan** (chosen, or the default of Chromium-family apps: Chromium, Chrome, Electron, `ChromiumVulkan.isChromiumFamily`, the same `chrome_100_percent.pak` rule as the `--no-sandbox` probe, checked host-side in the rootfs with `RootShell.resolveInRootfs`) takes `GpuRoute.CHROMIUM_VULKAN` where the GPU has Vulkan 1.1, on the Settings driver. That route skips the guest's Chromium probe and always adds `--no-sandbox --test-type`. Below.
- **libhybris+zink** takes `GpuRoute.ZINK` (the Zink backend, libhybris's X11 Vulkan platform, the compositor fence wait) where the APK has Mesa-Zink, the GPU has Vulkan 1.3 and the distro has its own Mesa EGL: [libhybris-zink.md](libhybris-zink.md). Without the distro's Mesa EGL the program starts on the Settings driver, and its page says so.
- Otherwise the program starts as before, with one logcat warning.

## Chromium on ANGLE over Vulkan

What the launch adds (`EntryLauncher.guiCommand`, only when the guest has libhybris's X11 Vulkan platform `/usr/lib/hybris/libhybris/vulkanplatform_x11.so` and the redirect library, and Exec picks no ozone platform other than x11):

- `HYBRIS_VULKANPLATFORM=x11`: libhybris's Vulkan with XCB surfaces, presented through TAWC-DRI and Xwayland.
- The on-screen keyboard for its text fields on X11 comes from TAWC's GTK module, which `RootfsEnv` sets for every program ([text-input.md](text-input.md) "X11 programs").
- `LD_AUDIT=/usr/share/tawc/libtawc-vkredirect.so` (`vkredirect/`, installed into the shared dir by `ChromiumVulkan.install`): every load of `libvulkan.so.1` or `libvulkan.so`, by name or by path, goes to libhybris's. ANGLE opens the Khronos loader Chromium ships next to its binary by full path; that loader finds no driver here (only SwiftShader's JSON), and with libhybris's loaded too the instances mix ("vkGetInstanceProcAddr: Invalid instance", GPU process exit 6). An audit library changes nothing on disk and only affects that program; tawcroot binds can't do it (a bind target is a directory).
- `CHROMIUM_VULKAN_FLAGS`: `--use-gl=angle --use-angle=vulkan --touch-events=enabled` and the features `Vulkan,VulkanFromANGLE,DefaultANGLEVulkan` (in one flag with the user's own, [location.md](location.md) "Chromium"), plus `--ozone-platform=x11 --disable-high-precision-scrolling`.

Why Vulkan compositing: with ANGLE's GL compositing Chromium needs an EGL window config whose native visual is the one it chose. TAWC's window manager (smithay's XWM) owns `_NET_WM_CM_S0`, so Chromium chooses the 32-bit ARGB visual, while ANGLE's XCB configs all carry the root (24-bit) visual: "No suitable EGL configs found for initialization" and software compositing. A Vulkan swapchain needs no EGL config. Wayland ozone is no option: Chromium's Wayland GPU path wants linux-dmabuf buffers.

Why not Zink for Chromium: on the S23 (Adreno 740, Mesa 25.3.6 Zink) render-to-texture results sometimes read back as zeros. glmark2-es2's `desktop` blur scene shows it every time (its blurred windows come out flat), with no GL error; Chromium shows it as navy boxes, white pages and grey triangles in fast scrolls (its window is ARGB, so the zeros are see-through). `ZINK_DEBUG=sync,flushsync,noreorder,norp,nogeneral,noopt` and `--ui-disable-partial-swap` change nothing; vkcube through the same X11 path is clean.

## Results (S23, Chromium 156, 2026-12-19, by hand in the Test distro)

- chrome://gpu: Canvas, Compositing, Rasterization, WebGL, WebGPU and Vulkan hardware accelerated; renderer "ANGLE (Qualcomm, Vulkan 1.3.128 (Adreno (TM) 740))".
- Fast flings on Wikipedia "Linux", 25 screenshots each: no corrupt frame (Zink: about a second of garbage per run). Only a large image not yet drawn in one frame.
- Idle, still page: 1.4 to 2.0% of a core in total (software path 1.7%, Zink 2.0%).
- A full-page animation runs at 120 rAF per second and SurfaceFlinger takes 125 frames per second from TAWC.

## Results (tablet, Mali-G77 MC9, Vulkan 1.1, 1.35.0 from the tile, 2026-12-19)

- chrome://gpu: the same features hardware accelerated; WebGPU names "Vulkan backend - Mali-G77 MC9".
- Fast flings: no corrupt or undrawn frame.
- Idle on about:blank: under 1% in total. Wikipedia's wide layout has a pulsing dot (a CSS animation), which keeps Chromium at about 90 frames per second: GPU route TAWC 120%, Chromium 158%, Xwayland 15% of a core; the software path on the same page TAWC 113%, Chromium 182%. Not the route's cost: every frame is a whole-window redraw either way ([performance.md](performance.md) "Not tried", partial redraws).

## Surface creation waits for the first configure

libhybris holds up `vkCreateXcbSurfaceKHR`/`vkCreateXlibSurfaceKHR` until TAWC has resized a new window, so that the first picture isn't small and a program that ignores resizes gets the right size. Until 1.49.0 every window paid up to 750 ms for it. Chromium creates a child window for each surface, its menus and dialogs included, on its GPU process's main thread, so an opening menu froze the browser for 0.77 s and the first page came 0.7 s later (tablet, 2026-12-23). Now only windows that somebody else can resize wait, 200 ms where the program listens for resizes: `configure_wait_for` in `vulkanplatform_x11.cpp`, rules in `TAWC_FORK.md`.

## Resizes (tablet, 1.37.0, 2026-12-19)

Every resize of the window (the on-screen keyboard opening or closing, a rotation) made Chromium restart its GPU process: `vkCreateSwapchainKHR() failed: -1000000000` (`VK_ERROR_SURFACE_LOST_KHR`) in Chromium's log, `E/vulkan: dequeueBuffer[2] failed: Resource temporarily unavailable (-11)` in logcat. Android's swapchain code disconnects the window before building a new swapchain on it and expects all old buffers forgotten; libhybris's `X11NativeWindow` ignored the disconnect. After a few crashes Chromium gives up on the GPU process and draws in software, so it looked like a first-run glitch: page focus lost (and the keyboard down) about a second after the keyboard opened, then fine. Fixed in libhybris (`X11NativeWindow::apiDisconnect`, as the Wayland window already had), 1.37.1. The GPU process is forked from the unsandboxed zygote, so `ps` shows it as `--type=zygote`; its start time tells a restart.

## Checks (tablet, 1.38.0, 2026-12-20)

The three things not tried before turning the default back on, Chromium 156 and Electron 45.8.2 on the Mali-G77, by hand in the Test distro (kit in `tmp/chromium-checks/`):

- **Video:** 720p VP9 and H.264, 12 s each, in front: 363 and 361 frames, none dropped (software drawing, Wayland: 3 and 2 dropped). With the window hidden behind the terminal 21 and 34 of about 350 were dropped: TAWC holds hidden clients back. No GPU process restart, no `E/vulkan`.
- **Screen sharing:** `getDisplayMedia` from Chromium on X11 still goes through TAWC's portal: Chromium's own picker, then TAWC's window list; 114 frames in 6 s of the shared window.
- **Electron:** launched from its tile with Default: the Vulkan flags, WebGL "ANGLE (ARM, Vulkan 1.1.177 (Mali-G77 MC9 ...))", GPU compositing and Vulkan on. Typing with Unexpected Keyboard reached its text field through the GTK module; its password field got a password keyboard (inputType 0x81, no learning).

## Open

- Electron apps whose real binary is a script elsewhere (VS Code's `/usr/share/code/bin/code`, Arch's `code-oss`) don't match the pak rule: their Default is the Settings driver, and Vulkan has to be picked.
- X11 Chromium has no Wayland text-input or fractional scale; it follows the GUI scale through Xft.dpi ([xwayland.md](xwayland.md) "X11 client scale"), and gets the on-screen keyboard through TAWC's GTK module ([text-input.md](text-input.md) "X11 programs").
- Not tested: hardware video decode (Chromium decodes in software here), WebGPU pages, VS Code itself, memory use; the S23 since 1.35.0.
