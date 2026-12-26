package me.phie.tawc.install

import me.phie.tawc.GraphicsBackend
import me.phie.tawc.Settings
import kotlin.math.roundToInt

/**
 * Environment variables passed to the in-rootfs login shell.
 *
 * Each install method's [InstallationMethod.startInside] spawns the
 * shell under `/usr/bin/env -i` so nothing Android (or proot/tawcroot)
 * leaks through; this map is the entire env the in-rootfs world sees
 * before `/etc/profile` runs. Distro `/etc/profile` files set their own
 * `PATH` unconditionally, so the in-rootfs PATH ultimately comes from
 * the distro — we set it here as well only to give scripts that read
 * `$PATH` before profile.d completes a sane fallback. `/usr/games` is
 * included because Debian installs graphical games such as SuperTuxKart
 * there while Arch puts them under the usual sbin/bin paths.
 *
 * Per-method tweak: `MOZ_DISABLE_*_SANDBOX` is set under proot only.
 * Firefox's per-subprocess sandboxes SIGSEGV under proot's ptrace
 * tracer; tawcroot/chroot have no tracer and let the sandbox come up
 * cleanly, so applying these vars there would weaken security for no
 * gain.
 *
 * Per-backend tweak: env diverges by [GraphicsBackend] (read fresh
 * from [Settings] on every spawn). Libhybris is the historical default
 * and keeps the libhybris dirs on `LD_LIBRARY_PATH`; gfxstream pins
 * Mesa's gfxstream Vulkan ICD via `VK_ICD_FILENAMES` and selects the
 * kumquat transport via `VIRTGPU_KUMQUAT=1`, and it deliberately keeps
 * libhybris off `LD_LIBRARY_PATH` so libhybris's `libvulkan.so.1`
 * doesn't shadow the distro vulkan-icd-loader. CPU forces software
 * rendering via `LIBGL_ALWAYS_SOFTWARE=1` + `GALLIUM_DRIVER=llvmpipe`
 * and leaves the Vulkan loader to pick up lavapipe on its own.
 * LibhybrisZink uses the distro Mesa for GL/GLES (Gallium driver pinned
 * to Zink) and puts libhybris's lib dir on `LD_LIBRARY_PATH` so
 * `dlopen("libvulkan.so.1")` lands on libhybris's libvulkan directly,
 * bypassing the distro Vulkan loader — libhybris isn't a loader-ABI
 * compliant ICD. See
 * [notes/libhybris-zink.md](../../../../../../../notes/libhybris-zink.md).
 */
internal object RootfsEnv {
    enum class Method { TAWCROOT, PROOT, CHROOT }

    /** Guest home dir: the guest runs as fake root. Also what a typed
     * `~` expands to in the manage-binds guest-path field. */
    const val GUEST_HOME = "/root"

    fun build(method: Method): Map<String, String> =
        build(method, Settings.graphicsBackend)

    /** [shell] is root's login shell ([RootShell.resolve]); it only
     *  becomes `SHELL` in the guest env — the argv every spawn execs
     *  is chosen by the caller. */
    fun build(
        method: Method,
        backend: GraphicsBackend,
        shell: String = RootShell.DEFAULT,
    ): Map<String, String> = buildMap {
        put("PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/usr/games")
        put("HOME", GUEST_HOME)
        // login(1) normally sets USER/LOGNAME; we exec bash directly,
        // and bash doesn't, so scripts (and distro title-setting
        // PROMPT_COMMANDs) would otherwise see them empty.
        put("USER", "root")
        put("LOGNAME", "root")
        // Also normally login(1)'s job. Bash would fill it in from
        // passwd on its own, but non-bash shells and plain `-c`
        // spawns wouldn't, and GUI terminals launched from the
        // desktop read it to pick which shell to open.
        put("SHELL", shell)
        put("TMPDIR", "/tmp")
        // Wayland socket is exposed inside the rootfs at /usr/share/tawc/
        // via the per-method bind of the host's <appData>/share/ dir
        // (the only thing we expose from the app data dir into rootfs
        // view — see notes/installation.md "/usr/share/tawc"). Wayland
        // clients honour absolute WAYLAND_DISPLAY directly, no /tmp
        // symlink needed.
        put("WAYLAND_DISPLAY", "/usr/share/tawc/wayland-0")
        put("XDG_RUNTIME_DIR", "/tmp")
        // pipewire-pulse from TAWC's audio stack (notes/audio.md);
        // the same path libpulse derives from XDG_RUNTIME_DIR, spelled
        // out so client.conf or a stray autospawn can't pick another.
        put("PULSE_SERVER", "unix:/tmp/pulse/native")
        // TAWC's per-distro session bus: notifications, the appearance
        // portal, GNOME apps' settings (notes/notifications.md). Unset
        // in test mode, where no bus runs.
        if (Settings.sessionBus) put("DBUS_SESSION_BUS_ADDRESS", me.phie.tawc.notify.SessionBus.ADDRESS)
        // Mozilla's programs relay all their Wayland traffic through a
        // thread of their own, against compositors that drop a client when
        // it hangs with a full socket. TAWC's sockets hold 4 MB
        // (`roomy_socket`), so that only costs time on every frame.
        put("MOZ_DISABLE_WAYLAND_PROXY", "1")
        // Qt apps follow GTK's light / dark (the settings.ini TAWC
        // writes, notes/appearance.md) through Qt's GTK 3 theme plugin.
        // Without the plugin Qt warns once and uses its default theme.
        put("QT_QPA_PLATFORMTHEME", "gtk3")
        // The on-screen keyboard where TAWC can't see text fields itself
        // (notes/text-input.md "IBus", "X11 programs"). Qt's and libibus's
        // IBus clients find TAWC's IBus as IBus's portal on the session
        // bus. Qt 6.8+ tries Wayland's text input first and takes IBus on
        // X11; Qt 5 and older Qt 6 read only QT_IM_MODULE. GTK 3 takes
        // TAWC's module, which on a Wayland display is GTK's own Wayland
        // module; GTK 2 and 4 don't know it and keep their usual pick.
        put("IBUS_USE_PORTAL", "1")
        put("QT_IM_MODULES", "wayland;ibus")
        put("QT_IM_MODULE", "ibus")
        put("GTK_IM_MODULE", "tawc")
        // The same file as a module of every GTK 3 program: without it
        // popovers can show their last change late (notes/text-input.md
        // "Popovers"). GTK 2 and 4 don't read this variable.
        put("GTK3_MODULES", me.phie.tawc.launcher.X11InputMethod.GUEST_MODULE)
        // Where GTK 4 finds TAWC's module for its lists (notes/gtk4-lists.md).
        put("GTK_PATH", me.phie.tawc.launcher.Gtk4Lists.GUEST_GTK_PATH)
        // An app with a GUI scale of its own gets it from [EntryLauncher].
        putAll(javaScale(Settings.outputScale))
        when (backend) {
            GraphicsBackend.LIBHYBRIS -> {
                // libhybris is laid down by [TawcInstaller] /
                // [LibhybrisInstallProvider] as real files under /usr/lib/hybris/
                // (a TAWC-owned namespace — /usr/local/lib/ stays free for the
                // user's own installs). gl-shims first so the libGL/libGLESv2
                // wrappers shadow any distro-shipped libs.
                put("LD_LIBRARY_PATH",
                    "${LibhybrisInstallProvider.GUEST_GL_SHIMS_DIR}:${LibhybrisInstallProvider.GUEST_LIB_DIR}")
                // No HYBRIS_*_DIR overrides needed — `scripts/build-libhybris.sh`
                // configures libhybris with `--prefix=/usr/lib/hybris
                // --libdir=/usr/lib/hybris`, so the PKGLIBDIR + LINKER_PLUGIN_DIR
                // macros baked into the .so files by the autotools build (see
                // deps/libhybris/hybris/{egl/ws.c, vulkan/ws.c, common/hooks.c})
                // already point at where [LibhybrisInstallProvider] copies the
                // plugin tree. Build-time bake > per-entry env override.
                put("HYBRIS_EGLPLATFORM", "wayland")
                put("HYBRIS_PATCH_CACHE", DriverCode.GUEST_DIR)
                // GTK uses libhybris GLES (→ AHB) instead of falling back to
                // its software/cairo path (→ wl_shm, optionally magenta-tinted —
                // see Settings.tintBuffersByType). See
                // notes/firefox.md "Why GDK_GL=gles:always". Libhybris-only —
                // under gfxstream we don't have a working GL path yet, so
                // GDK auto-pick / software fallback is the right behaviour.
                put("GDK_GL", "gles:always")
                // Only Mozilla's programs read it. They keep WebGL pictures on
                // the GPU when they have a DRM device, and libhybris does the
                // rest (notes/firefox.md "WebGL"). Any file does that they
                // can open for writing; not being a device, it makes the
                // distro's libgbm give up at once.
                put("MOZ_DRM_DEVICE", "/proc/self/comm")
            }
            GraphicsBackend.CPU -> {
                // Software-only path: don't put libhybris on
                // LD_LIBRARY_PATH (so the distro Mesa loads), don't
                // pin a Vulkan ICD (so the distro vulkan-icd-loader
                // auto-picks lavapipe from /usr/share/vulkan/icd.d/
                // if vulkan-swrast is installed). Force Mesa onto
                // llvmpipe regardless of any DRI device that might
                // otherwise be probed. No GDK_GL override — let GTK
                // fall through to its default renderer on llvmpipe.
                put("LIBGL_ALWAYS_SOFTWARE", "1")
                put("GALLIUM_DRIVER", "llvmpipe")
            }
            GraphicsBackend.GFXSTREAM -> {
                // gfxstream path: use the distro Vulkan loader, pin it
                // to our kumquat-enabled ICD, and dial the compositor's
                // kumquat socket exposed through /usr/share/tawc/.
                put("VK_ICD_FILENAMES", BridgeInstallProvider.GUEST_ICD_PATH)
                put("VIRTGPU_KUMQUAT", "1")
                put("VIRTGPU_KUMQUAT_GPU_SOCKET", "/usr/share/tawc/kumquat-gpu-0")
            }
            GraphicsBackend.LIBHYBRIS_ZINK -> {
                // Two prefix dirs on LD_LIBRARY_PATH (order matters,
                // earlier wins):
                //   1. /usr/lib/mesa-zink/      — our patched libEGL_mesa.so.0
                //      + libgallium-*.so + libgbm.so.1, shipped by
                //      [MesaZinkInstallProvider]. Our libEGL_mesa carries
                //      `06-tawc-zink-nokms.patch` to fall through to
                //      Zink+Kopper when no DRM device is available; the
                //      distro's libEGL_mesa lacks the patch and would
                //      silently go to llvmpipe. Libglvnd's libEGL.so.1
                //      reads the mesa vendor JSON (we keep its lex-order
                //      precedence via `__EGL_VENDOR_LIBRARY_FILENAMES`
                //      below) and dlopen's libEGL_mesa.so.0 — putting our
                //      dir first makes dlopen pick ours.
                //   2. /usr/lib/hybris-vulkan-only/  — symlink dir holding
                //      only `libvulkan.so.1` → libhybris's libvulkan. Zink
                //      dlopens libvulkan.so.1 to drive its Vulkan backend;
                //      this shadow points it at libhybris (the same path
                //      the LIBHYBRIS backend uses for native Vulkan apps).
                //      Using the vulkan-only shim rather than
                //      /usr/lib/hybris itself avoids shadowing libhybris's
                //      libEGL.so.1 / libGLESv2.so.2 — those would
                //      out-rank Mesa on the GL/GLES path and defeat the
                //      whole point of this backend.
                put("LD_LIBRARY_PATH",
                    "${MesaZinkInstallProvider.GUEST_LIB_DIR}:${LibhybrisInstallProvider.GUEST_VULKAN_ONLY_DIR}")
                // Force Gallium to pick Zink even when the distro Mesa has
                // hardware drivers compiled in. Without this Mesa probes
                // /dev/dri/* first and falls back to llvmpipe when nothing
                // matches — never reaching Zink.
                put("MESA_LOADER_DRIVER_OVERRIDE", "zink")
                put("HYBRIS_PATCH_CACHE", DriverCode.GUEST_DIR)
                // Libglvnd's libEGL otherwise hits libhybris's vendor JSON
                // (00_libhybris.json) before Mesa's (50_mesa.json) and
                // dispatches EGL straight to libhybris's GLES-only libEGL,
                // bypassing Zink. Pin the vendor list to Mesa's entry.
                put("__EGL_VENDOR_LIBRARY_FILENAMES", "/usr/share/glvnd/egl_vendor.d/50_mesa.json")
                // Read only by our Mesa patches (deps/mesa-patches/mesa/06-10):
                // the vendor WSI makes every AHB RGBA_8888, and a BGRA
                // swapchain over one hangs Adreno, so window configs are
                // RGBA-ordered (06, 07, 10).
                put("TAWC_ZINK_RGBA_WINDOW", "1")
                // X11 EGL goes Kopper-Zink without DRI3 or /dev/dri; X11
                // windows present through libhybris's XCB surface (07, 09).
                put("LIBGL_KOPPER_DRI2", "1")
                // Chromium's Wayland GPU process asks for GBM with no
                // display; take it as surfaceless (08).
                put("TAWC_ZINK_SURFACELESS_GBM", "1")
            }
        }
        put("DISPLAY", ":0")
        // SDL2 prefers X11 when DISPLAY is set, but our Xwayland is
        // GLAMOR-disabled — SDL apps that probe X11 die on createWindow.
        // Force Wayland-first.
        put("SDL_VIDEODRIVER", "wayland,x11")
        // No udev runs in a rootfs: SDL finds game controllers by
        // scanning and inotify-watching /dev/input itself, where
        // tawcroot serves TAWC's (notes/gamepads.md).
        put("SDL_JOYSTICK_DISABLE_UDEV", "1")
        // Chromium/Electron's ozone auto-pick keys off this; unset they
        // fall back to X11 via Xwayland.
        put("XDG_SESSION_TYPE", "wayland")
        // Electron's sandbox can't come up under any method (no user
        // namespaces, setuid helper vs NO_NEW_PRIVS, and it refuses to
        // run as root anyway). Electron reads this as --no-sandbox.
        put("ELECTRON_DISABLE_SANDBOX", "1")
        if (method == Method.PROOT) {
            put("MOZ_DISABLE_CONTENT_SANDBOX", "1")
            put("MOZ_DISABLE_GPU_SANDBOX", "1")
            put("MOZ_DISABLE_RDD_SANDBOX", "1")
            put("MOZ_DISABLE_SOCKET_PROCESS_SANDBOX", "1")
            put("MOZ_DISABLE_UTILITY_SANDBOX", "1")
            put("MOZ_DISABLE_GMP_SANDBOX", "1")
            put("MOZ_DISABLE_VR_SANDBOX", "1")
        }
    }

    /**
     * Java draws at the GUI scale (Swing, AWT: X11 programs). It ignores
     * `Xft.dpi` and knows whole numbers only, rounded here as for GTK
     * (`advertise_dpi` in xwayland.rs).
     */
    fun javaScale(scale: Float): Map<String, String> =
        mapOf("J2D_UISCALE" to scale.roundToInt().coerceAtLeast(1).toString())

    /**
     * `/usr/bin/env -i -C /root KEY=VAL …` argv prefix. Each entry is
     * one argv element so callers don't have to worry about quoting
     * values that contain spaces. Dest is the in-rootfs `/usr/bin/env`
     * (resolved by tawcroot/proot path translation, or by the kernel
     * after chroot).
     *
     * `-C /root` chdir's to root's home before exec'ing the shell, so
     * an interactive `bash -l` lands in `/root` instead of wherever the
     * host-side cwd happened to translate to (`/` for chroot's
     * post-chroot cwd). Matches `HOME=/root` set above. Requires GNU
     * env (coreutils ≥ 9.0). Tawcroot passes [chdir] false and starts
     * in `<rootfs>/root` instead, which tawcroot reads as guest `/root`,
     * so BusyBox and older coreutils env work in custom imports.
     */
    fun envArgv(method: Method): List<String> = envArgv(method, Settings.graphicsBackend)

    fun envArgv(
        method: Method,
        backend: GraphicsBackend,
        shell: String = RootShell.DEFAULT,
        chdir: Boolean = true,
    ): List<String> {
        val out = ArrayList<String>(4 + 16)
        out += "/usr/bin/env"
        out += "-i"
        if (chdir) {
            out += "-C"
            out += GUEST_HOME
        }
        for ((k, v) in build(method, backend, shell)) out += "$k=$v"
        return out
    }
}
