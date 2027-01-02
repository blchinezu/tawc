# Notes Index

Start here when looking for durable project context. `AGENTS.md` keeps only always-needed operating rules; detailed design/build/test information belongs in these notes. Future-work plans live in [`../plans/`](../plans/).

## Build, Install, Test

- [building.md](building.md) - host packages, env vars, vendored deps, component builds, APK assembly.
- [installation.md](installation.md) - in-app installer, distro state machine, install methods, shipped rootfs files, integrity policy.
- [external-binds.md](external-binds.md) - per-install binds of host dirs (e.g. shared storage) into the rootfs; all-files-access gating.
- [remote-folders.md](remote-folders.md) - folders of other machines over SSH in a distro and in the sidebar of Files: what the user sees, the copies, how tawcroot asks the app, the connection.
- [testing.md](testing.md) - integration-test layout, backend pins, test deps, debug app, input injection.
- [performance.md](performance.md) - frame pacing, launch and power: numbers, what was tried with its verdict, how to measure.
- [cache-proxy.md](cache-proxy.md) - dev mirror cache behavior and safety rules.
- [emulator.md](emulator.md) - AVD setup, rooted/rootless workflows, x86_64 limitations.
- [release.md](release.md) - versioning scheme, release prep/publish steps, keystore rules.
- [reproducible-builds.md](reproducible-builds.md) - why releases build in F-Droid's image, signing flags, drift risks.
- [licensing.md](licensing.md) - MIT sources vs GPLv3 binary, what makes it so, and how the notice/attribution obligations are met.

## Runtime Architecture

- [architecture.md](architecture.md) - compositor module layout and Smithay integration.
- [android.md](android.md) - Android platform integration, sockets, SELinux, app-private state.
- [exec-broker.md](exec-broker.md) - debug broker protocol, host helper, action model, security.
- [ando.md](ando.md) - production `ando <cmd>` broker: run Android commands from inside the rootfs.
- [rendering.md](rendering.md) - window management, coordinates, SHM/AHB rendering behavior.
- [session-service.md](session-service.md) - the one foreground service: holds, stray tail, notification, Exit; phantom process killer.
- [rootfs-sessions.md](rootfs-sessions.md) - session invariant for rootfs entry paths.
- [log-screen.md](log-screen.md) - shared operation/log-screen UI abstraction.
- [home.md](home.md) - TAWC's own screens: the four places, pages, where a setting belongs, distro colors.
- [levels.md](levels.md) - how apps run (size, touch, battery): the same settings for all of TAWC, a distro and an app, and which one counts.
- [launcher.md](launcher.md) - a distro's programs: `.desktop` scanner, store, launching, websites as apps.
- [app-installer.md](app-installer.md) - the catalog ("Install apps"): the page, per-app install scripts (`assets/apps/`), how to add an app, the container test harness.
- [terminal.md](terminal.md) - in-app per-distro terminal (vendored termux terminal modules, tawcroot pty spawn path).
- [remote-access.md](remote-access.md) - ssh into a distro from anywhere via the sshyeet.com relay: Rust client (`remote/`), trust model, protocol, tests.
- [zerotier.md](zerotier.md) - TAWC's own ZeroTier node and per-distro networks through a TAWC-only VPN: core build, bridge, start gate.
- [distro-lock.md](distro-lock.md) - locking a distro or a single tile behind the fingerprint or screen lock: what asks, when it locks again, the prompt.
- [battery.md](battery.md) - throttling, pausing and closing Linux apps in the background, per distro and per app; what holds it off, waking a paused app; pausing single windows of Firefox and Zen; resolution and GUI scale per window, automatic GUI scale; blur in Android's recent apps.
- [syncthing.md](syncthing.md) - Syncthing per distro from a tile: setup, ports, the logged-in link, its own notification, stopping.
- [keepassxc.md](keepassxc.md) - KeePassXC's databases open with the fingerprint or the lock password: when it asks, how they are handed over and kept. Its global Auto-Type.
- [shortcuts.md](shortcuts.md) - key combinations of Linux programs that work in other windows, and programs that type into them: the GlobalShortcuts and RemoteDesktop portals.
- [location.md](location.md) - the phone's location for Linux browsers: the Location portal.
- [debloater.md](debloater.md) - Android Debloater: the list, the adb connection to the device itself, pairing, Wireless debugging, ratings.
- [apk-install.md](apk-install.md) - Installing Android apps over adb: "Open with", from Files in a distro, bundles, Google's check; TAWC's own update check.
- [sync.md](sync.md) - Tiles, apps, packages, repositories and ZeroTier networks kept the same between devices through a folder: format, merging, background installs.
- [multi-activity.md](multi-activity.md) - one-Android-task-per-window design and implementation notes; more than one display (DeX).
- [task-icons-window-index.md](task-icons-window-index.md) - task recents icons/labels and Kotlin open-window metadata mirror.

## Graphics Backends

- [gpu-strategy.md](gpu-strategy.md) - overall GPU strategy and buffer-sharing background; libhybris is the working production default.
- [wsi-layer.md](wsi-layer.md) - libhybris Wayland EGL/Vulkan WSI details.
- [gfxstream-bridge.md](gfxstream-bridge.md) - experimental gfxstream/kumquat backend; Vulkan via AHB works on physical hardware, but it is partial and not production-ready.
- [gpu-programs.md](gpu-programs.md) - the graphics driver per program: Vulkan (Chromium-family apps on ANGLE over Vulkan, LD_AUDIT redirect, Vulkan compositing on X11, the default for them), the backends, libhybris+zink (unstable).
- [libhybris-zink.md](libhybris-zink.md) - libhybris+Zink backend (desktop GL over Vulkan 1.3), the "libhybris+zink (unstable)" Graphics choice; Mesa patches, X11 route, device gate, the Adreno render-to-texture fault.
- [xwayland.md](xwayland.md) - bionic-built Xwayland, TAWC-DRI, and X11 client support.

## Input And Apps

- [input.md](input.md) - touch, mouse/pointer, cursor, and Android Back behavior.
- [drag-and-drop.md](drag-and-drop.md) - drags within a window, and the finger gesture for them.
- [text-input.md](text-input.md) - Android IME to `zwp_text_input_v3` bridge.
- [gtk4-lists.md](gtk4-lists.md) - TAWC's GTK 4 module: long lists scroll without filling rows again, the fault in GTK, how it is tested.
- [clipboard.md](clipboard.md) - Android/Wayland clipboard bridge: announce-only syncs, paste-time fetch, eager client mirror.
- [audio.md](audio.md) - PipeWire in the rootfs bridged to AudioTrack/AudioRecord over FIFOs: lifetime, microphone gating, device picks.
- [camera.md](camera.md) - virtual `/dev/video*` webcams: tawcroot's V4L2 emulation and the app's camera server protocol.
- [video.md](video.md) - hardware video in Firefox and Zen: why decoding and encoding were tried and dropped.
- [gamepads.md](gamepads.md) - Android game controllers as `/dev/input/event*` joysticks: capture, the broker protocol, tawcroot's evdev emulation, the debug `gamepad` action.
- [screen-sharing.md](screen-sharing.md) - sharing a Linux window or the Android screen from Firefox, Chromium, OBS: the ScreenCast portal, the picker, capture, `tawc-share` and PipeWire.
- [notifications.md](notifications.md) - Linux app notifications as Android ones: per-distro session bus, the Kotlin notification server, taps raising the app's window.
- [appearance.md](appearance.md) - light, dark and black for TAWC, light and dark for its Linux apps: the Settings portal on the session bus, GTK 3 fallback, accent colour.
- [firefox.md](firefox.md) - Firefox setup, libhybris fixes, browser-specific issues.

## Rootfs Methods And Distros

- [tawcroot/](tawcroot/README.md) - systrap-based rootless runtime architecture and implementation notes (split into topic files).
- [proot.md](proot.md) - debug-only Termux/proot install method.
- [chroot.md](chroot.md) - debug-only root `chroot(2)` install method.
- [distro-abstraction.md](distro-abstraction.md) - distro definition/refactor notes.
- [distro-options.md](distro-options.md) - survey of viable glibc distros.

## Maintenance Rules

- Keep notes factual and current. Prefer correcting stale prose over adding warnings around it.
- Move long historical logs out of current-state sections when they start obscuring the present design.
- Link issues only for active unresolved work. When an issue is solved, delete it and move still-useful context here.
- Keep future-work plans in [`../plans/`](../plans/) instead of mixing them into current-state notes.
