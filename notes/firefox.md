# Firefox

Firefox renders via the libhybris Wayland EGL platform against the Adreno
660 vendor driver. Window chrome goes through AHB; fragments of content can
fall back to SHM (no `zwp_linux_dmabuf_v1` support yet in this compositor).

**Status (2026-05-19):** Works under tawcroot with **no Firefox-specific configuration needed to run**: no env vars, no autoconfig `firefox.cfg`, no GPU-process prefs. Tested on Arch Linux ARM (Firefox 150.0.1), Void Linux (150.0.2), and Manjaro ARM (141.0.3). The `libhybris::test_firefox_renders_via_ahb` integration test passes on the OnePlus 9 against all three distros. The earlier "Firefox closed unexpectedly while starting" recovery-dialog symptom and the tawcroot-side parent-process SEGV (Mozilla's `shm_open(3)` against an unbacked `/dev/shm`) are both fixed by the in-handler `/dev/shm` memfd emulation in `tawcroot/src/shm.c`.

**Defaults TAWC adds.** `FirefoxDefaults` writes them when missing, before every spawn, so they also reach browsers installed by hand or by an older TAWC: OpenH264 back on where Debian turned it off (see "OpenH264" below), and the shader cache, `pref("gfx.webrender.program-binary-disk", true);` in `browser/defaults/preferences/tawc.js` under `/usr/lib/firefox`, `/usr/lib/firefox-esr` and, since 1.47.0, Zen's `/opt/zen` (Zen's updater keeps the file: it isn't in `precomplete`). Up to 1.46 the Firefox install scripts wrote it. Firefox keeps compiled shaders on disk by default only on Windows and Android; turning it on brought a warm start's first paint about 0.3 s sooner on the Lenovo Tab P11 Pro Gen 2 (2026-12-15). They are defaults, so about:config still overrides them.

**Memory defaults** (`FirefoxDefaults.BROWSER_FILE`, `browser/defaults/preferences/tawc-browser.js` for Firefox and Zen alike; rewritten when missing or different, so further prefs for both browsers belong here). Checked against Firefox 162.0.1's source; none is set by Zen itself:

- `browser.tabs.unloadOnLowMemory` true (off by default on Linux) and `browser.low_commit_space_threshold_percent` 10 instead of 5: while the browser is used, it reads `/proc/meminfo` (Android's in the guest) every 5 s, every second when low, and each time that `MemAvailable` is at or below 10% of `MemTotal` it unloads one tab that wasn't looked at for 10 minutes (`browser.tabs.min_inactive_duration_before_unload`). Never the selected tab, one that plays media, is in a call or in picture-in-picture, or a private window's; pinned tabs last. With no tab left it sends itself one memory pressure event. 10% because Android frees memory by killing apps before 5% is reached; the Lenovo tablet (8 GB) has 50 to 65% available in normal use.
- `dom.ipc.processPrelaunch.fission.number` 1 instead of 3, Firefox for Android's value: spare content processes kept ready for the next site.

**Zen's extra defaults** (1.48.0, `FirefoxDefaults.ZEN_FILES`, rewritten when missing or different, for every profile):

- `browser/defaults/preferences/tawc-zen.js`: `zen.theme.content-element-separation` 0 instead of 8, so no border around the page.
- `tawc.cfg` plus `defaults/pref/tawc-config.js` (AutoConfig with the sandbox off): registers a style sheet that hides Zen's top bar in fullscreen (F11). Zen moves `#nav-bar` out of `#navigator-toolbox`, the part Firefox slides away, so it stayed. The rule follows Firefox's own `fullscreenNavToolboxHidden` mark: the bar comes back with the mouse or a finger at the top edge (Firefox watches one pixel there, the sheet makes it 8) or Ctrl+L, a tap on the page hides it, and `browser.fullscreen.autohide` off keeps it. No pref in Zen does this; its compact mode "Hide both" also hides it outside fullscreen and, without borders, leaves nothing to tap.
- A browser doesn't start when `general.config.filename` names a missing file, hence the writing order. A config of the user's own (`defaults/pref/config-prefs.js`) sorts so that it wins; then the bar stays.

**Zen** (checked 2026-12-22, 1.27.1b on Gecko 162.0.1): of its own defaults none changes graphics or media here (`gfx.webrender.compositor` is on in Firefox 162 too). OpenH264 is on. H.264 video needs the system's libavcodec, as in Debian's Firefox (notes/app-installer.md "Browser codecs"). On the Lenovo tablet it equals Debian's Firefox 162 (three rounds each, in turn): first paint 1.7 and 1.76 s, 98% of frames made while scrolling at 118 fps, 1080p H.264, VP9 and AV1 with 0 to 2 of 361 frames dropped, a call at 720p and 20 fps without freezes or lost sound (the camera's limit in a dim room).

**Ubuntu 24.04:** its own `firefox` package is a snap stub (and `snapd` is pinned out, notes/distro-options.md "Ubuntu"), so Install apps installs Mozilla's build from `packages.mozilla.org` there (notes/app-installer.md "Ubuntu"). Lyornzen's fork ran Mozilla's tarball on a Galaxy Tab S9 (2026-10-01) with WebRender and libhybris EGL working, same as elsewhere.

## Launching

```bash
scripts/rootfs-run.sh 'firefox --no-remote'
```

No autoconfig prefs and no Firefox-specific env vars. `GDK_GL=gles:always` is
set on every spawn by the in-rootfs `env -i` wrapper (see
`RootfsEnv.kt` and "Why GDK_GL=gles:always" below). Wayland backend
and hardware acceleration are auto-selected when `WAYLAND_DISPLAY` is set
and no `DISPLAY` socket is reachable; the older `MOZ_ENABLE_WAYLAND=1` /
`MOZ_ACCELERATED=1` / `DISPLAY=` opt-ins are no longer required, and the
former `widget.dmabuf.force-enabled` / `gfx.webrender.*` / `layers.gpu-
process.enabled` autoconfig has been removed — Firefox auto-detects
WebRender + dmabuf via libhybris's EGL stubs (see "libhybris fixes for
Firefox" below) and the GPU process spawns cleanly under tawcroot's
seccomp denial path.

### Sandbox

We do **not** set any `MOZ_DISABLE_*_SANDBOX` vars under either chroot
or tawcroot. Firefox 150 sandboxes content / RDD / socket processes via
seccomp-bpf + the SandboxBroker file ACL even though the OnePlus 9
stock kernel (5.4) lacks `CONFIG_USER_NS`, `CONFIG_PID_NS`, and
`CONFIG_IPC_NS`. The pieces that are present (`UTS_NS`, `NET_NS`,
`CGROUP_NS`, `SECCOMP_FILTER`, `BPF_SYSCALL`) plus chroot are enough
for Firefox to fall back gracefully — chroot-mode child processes end
up with `Seccomp: 2` (filter mode) and `NoNewPrivs: 1`. Disabling the
sandboxes also makes Firefox display an in-page "your configuration is
unsupported and less secure" warning banner. SELinux isn't a blocker —
we run in the `magisk` domain with full caps. (See `notes/android.md`
for the SELinux setup.)

Under **tawcroot**, the same `seccomp(SECCOMP_SET_MODE_FILTER)` /
`prctl(PR_SET_SECCOMP)` calls Mozilla makes are validated and
fake-accepted: nothing is installed. We can't honestly stack Mozilla's
BPF on top of tawcroot's filter: a guest filter could kill tawcroot's
raw-syscall stub, return errno before our translation trap, or route
`SIGSYS` to a guest-owned handler. See
`notes/tawcroot/status.md` §"Accepted syscall-fidelity divergences" and
`tawcroot/src/syscalls_control.c::handle_seccomp`.

For tawcroot, `/dev/shm` is emulated in-handler via `memfd_create`
(`tawcroot/src/shm.c`) — no host bind. `shm_open(3)` calls land in the
SIGSYS handler, which creates a `memfd_create(MFD_ALLOW_SEALING)`-
backed segment (in the IPC broker, so names are shared by every
process of the rootfs) and hands an fd for it back to the guest.

### Memfd read-only reopen

Android SELinux denies `open` on `/proc/self/fd/<memfd>`
(`appdomain_tmpfs`). Firefox's parent probes exactly that in
`HaveMemfd()` (`ipc/glue/SharedMemoryPlatform_posix.cpp`) and uses it
for every freezable region's read-only handle. On failure it falls back
to unsealed `shm_open`, while children skip the probe, assume
memfd+seals, and since Firefox 156 `IsSafeToMap` rejects any handle
without `F_SEAL_SHRINK`: every content process SEGVs, "Gah. Your tab
just crashed" even on `about:blank`.

tawcroot handles the denial: a narrower-mode reopen of a memfd that is
still private to the process (no other fd, no mapping — always true for
the probe and for `CreateImpl`, which reopens before `ftruncate`)
migrates it to an unnamed `O_TMPFILE`, which *can* be reopened, and
emulates `F_ADD_SEALS`/`F_GET_SEALS` for such files (seals live in the
file's mode bits, so a child receiving the frozen fd over IPC reads
them too). See notes/tawcroot/bootstrap-and-modules.md "/dev/shm". So
the parent takes its memfd path, ordinary segments stay real sealed
memfds, and only freezable ones become files.

proot and chroot have no such workaround. We no longer set
`MOZ_SHM_NO_SEALS=1` (upstream's testing opt-out: all processes skip
seals) anywhere, so Firefox tabs may crash under those debug methods
when the reopen is denied; setting it by hand in the guest env is the
escape hatch.

### Why GDK_GL=gles:always

Set chroot-wide by `RootfsEnv.kt`. With `gles:always`, GTK uses
GLES via libhybris's vendor EGL, producing AHB buffers for the window
chrome. Default GTK behaviour probes for desktop GL/GLX, fails through
our shim's NULL stubs, and falls back to its software/cairo path —
which presents via SHM and shows up magenta-tinted in the compositor
(GTK chrome only; Firefox's WebRender content still goes through libGL
→ AHB cleanly). `GDK_GL=disabled` is the same SHM path, just reached
explicitly.

The `gles:always` path requires the libGLESv2 shim (see "GL Library
Shims" below) to provide GLX stubs. Without the stubs, libepoxy (GTK's
GL dispatch) aborts when probing for GLX symbols in a GLES-only
library.

## GL Library Shims

Android has GLES only -- no desktop GL, no GLX. But Firefox and GTK have conflicting
GL library requirements:

- **Firefox (WebRender):** `dlsym(libGL_handle, "glBindTexture")` -- resolves GLES
  symbols from `libGL.so`. Without it in `LD_LIBRARY_PATH`, Firefox loads the system
  Mesa `/usr/lib/libGL.so` which doesn't work with the Android GPU.

- **GTK/libepoxy:** `dlsym(libGLESv2_handle, "glXGetCurrentContext")` -- probes for
  GLX to detect context type. Aborts if the probe produces an error (vs returning NULL).

**Solution:** Shim libraries in `/usr/lib/hybris/gl-shims/` that re-export libhybris GLES symbols
AND provide GLX stubs returning NULL (indicating "no GLX context, use EGL"):

```
libGL.so         -- shim: GLX stubs + DT_NEEDED libGL.so.1
libGL.so.1       -> libGLESv2.so.2 (symlink)
libGLESv2.so.2   -- shim: GLX stubs + DT_NEEDED libGLESv2_hybris.so
libGLESv2.so     -> libGLESv2.so.2 (symlink)
libGLESv2_hybris.so -- actual libhybris GLES (soname patched to break cycle)
```

The real libhybris library is renamed to `libGLESv2_hybris.so` (with `patchelf --set-soname`)
to prevent circular DT_NEEDED resolution.

Built host-side by `scripts/build-libhybris.sh` and bundled in the APK as
`assets/libhybris/<abi>.tar`; copied into each rootfs at `/usr/lib/hybris/` as
real files by `LibhybrisInstallProvider`. Source: `deps/libhybris-shims/libgl-shim.c`,
`deps/libhybris-shims/libglesv2-shim.c`.

## libhybris fixes for Firefox

These live as patches in our libhybris fork (see `libhybris/TAWC_FORK.md`):

1. **`eglQueryDeviceStringEXT` / `eglQueryDisplayAttribEXT` stubs** —
   Firefox's `glxtest -w` null-checks these via `eglGetProcAddress` and
   bails ("EGL test failed" → `Feature::HW_COMPOSITING` ForceDisabled →
   software WebRender) when they're NULL. The stubs honestly return
   "no info" (NULL / EGL_FALSE) without advertising
   `EGL_EXT_device_query`.
2. **Attach + commit inside `queueBuffer`** — Adreno's WebRender path
   pushes frames through `queueBuffer` from a driver-internal thread
   that never calls `eglSwapBuffers`, so upstream libhybris's
   `finishSwap`-driven attach never fires. `queueBuffer` attaches and
   commits its buffer itself, so the submission path doesn't depend on
   `eglSwapBuffers`. Without this patch: confirmed black screen on
   Pixel 4a (Adreno 618).
3. **`NATIVE_WINDOW_BUFFER_AGE` returns `0`** — upstream libhybris
   returned a hardcoded `2`. WebRender believes that, layers partial-
   present damage on top of what was "2 frames ago", but the pool-slot
   rotation means the slot actually holds some other old frame's
   content. Result: the hamburger menu on Wikipedia flickers between
   old scrolled states for ~10 frames after a tap burst. Returning `0`
   ("content undefined") disables partial-present on the client and
   fixes it. See `notes/wsi-layer.md`.

## OpenH264: the camera in calls (2026-12-16)

Debian's `firefox` and `firefox-esr` turn off the OpenH264 plugin in `/etc/firefox/firefox.js` (`/etc/firefox-esr/firefox-esr.js`). It is the only H.264 encoder Firefox uses for calls on Linux without VA-API. With it off, a site that picks H.264 (Teams in Firefox, reported by the user) gets no picture from the camera, and nothing says so: sound works and the self-view shows the camera.

Why it fails silently: on an accelerated GPU Firefox counts "hardware H.264 for WebRTC" as available (`DefaultCodecPreferences::HardwareH264EnabledStatic`; on Linux no probe stands behind that feature), so it still offers H.264, then finds no encoder (`WebrtcVideoCodecFactory.cpp`) and sends 0 frames. With software GL, in a container for example, it does not offer H.264 at all. Debian's `libavcodec`, which TAWC skips because `APT::Install-Recommends` is 0, does not help: still 0 frames.

`FirefoxDefaults.apply` runs on every tawcroot spawn. Where the distro's file turns the plugin off and `/etc/firefox/00-tawc.js` (or the `-esr` one) does not exist, it writes that file with two prefs:

- `media.gmp-gmpopenh264.enabled` true. Firefox then downloads the plugin (about 0.5 MB, from Cisco) into the profile, about 20 s after it starts.
- `media.gmp-manager.secondsBetweenChecks` 600. Firefox looks for plugins at startup, but at most once a day, so a profile that looked before the file appeared would go without the plugin for up to a day (seen: not there 2 minutes after the start; with this pref, after 24 s). The cost is one small request to Mozilla's update server per start.

Files in `/etc/firefox` load in reverse name order, so the name must sort before `firefox.js` to win: `tawc.js` and `zz-tawc.js` lose, and so does a file in `browser/defaults/preferences/`. The file is written only when missing, so an edited or emptied one stays, and `about:config` wins over it. Not covered: Firefox installed and started from a terminal that was already open; the next thing TAWC starts writes the file, and the next Firefox start reads it.

Measured on the Lenovo Tab P11 Pro Gen 2, Firefox 162, TAWC's front camera at 1280x720 in a 12 s call from a page to itself: plugin off, H.264 sends 0 frames (VP8 251); plugin on, H.264 sends 234 and all arrive. To check on a device: `about:addons`, Plugins shows OpenH264 as active; during a call `about:webrtc` shows the codec and the frames encoded.

## libpci probe (tawcroot-side fix)

Mozilla's `glxtest` probe `dlopen`s `libpci.so.3` and calls `pci_init()`
to enumerate PCI devices for vendor/driver identification. Android
exposes `/proc/bus/pci/devices` as an unreadable placeholder
(`-?????????`); libpci's procfs back-end calls its default error
handler — `exit(1)` — when the open fails, killing the entire
`glxtest` subprocess with no output. Mozilla treats `glxtest`'s
non-zero exit as "GPU probe failed" and force-disables
`HW_COMPOSITING`; Firefox then falls back to software WebRender +
`WaylandBufferSHM` (cairo upload into wl_shm), and you see the chrome
+ content rendering through the SHM path with the magenta tint.

Distro-distinguishing detail: **the failure is gated on whether the
distro ships `libpci.so.3` at all**, not on the Firefox version. Arch
and Void's mesa/vulkan/gtk dep graph pulls in `pciutils`; Manjaro
ARM's doesn't. Without `libpci.so.3` on the loader path Mozilla's
`dlopen` returns NULL and `glxtest` takes the harmless
"WARNING / libpci missing" branch, which is why Manjaro worked and
Arch/Void didn't until this fix.

The fix lives in tawcroot, not libhybris: `handle_openat` in
`tawcroot/src/syscalls_fs.c` matches `/proc/bus/pci/devices` (both
absolute and fd-relative) and returns an empty memfd via
`open_proc_bus_pci_devices_shadow()`. libpci handles "zero devices
visible" as the legitimate empty-list state — it returns an empty list,
Mozilla's PCI probe completes silently, and `glxtest` continues to
the EGL probe (Adreno 660 → not blocklisted → WebRender enabled).
Same shape as the existing `/proc/sys/kernel/overflow{uid,gid}`
shadow. Covered by `phase1::test_proc_bus_pci_devices_synthesis`.

## Killing and Restarting

```bash
adb shell "su -c 'killall firefox'"
```

The wayland flush shim (`libwayland-flush-shim.so`) is no longer needed.

## Startup-crash safe-mode relaunch (June 2026)

Every hard kill (test harness `stop()`, app death) counts as a
startup crash because `toolkit.startup.last_success` only updates on
clean shutdown. Once `toolkit.startup.recent_crashes` passes
`toolkit.startup.max_resumed_crashes` (3), each launch **silently
fork+execs itself** with `MOZ_SAFE_MODE_RESTART=1` and the original
process exits 0 — no window, no output. Diagnosed June 2026 when both
firefox integration tests failed: the relaunch additionally wedged on
a tawcroot exec_lock leak (the lock is gone; regression test
`prod_vfork_exec_then_fork_exec_no_lock_leak`); with
that fixed, the relaunch would instead come up in safe mode, which
forces software rendering and breaks the AHB assertions.

The integration tests neutralize the detector by writing
`user_pref("toolkit.startup.max_resumed_crashes", -1);` to each
profile's `user.js` before launching — see
`helpers::firefox_profile_cleanup`. A real user whose Firefox is
repeatedly killed un-cleanly (app swiped away, Android lowmem) gets
the safe-mode relaunch by design; that's upstream behavior, not a
TAWC bug.

## Hardware video decoding

Tried 2026-12-23, not built. The idea was a Firefox media plugin (GMP, loaded through `MOZ_GMP_PATH`) that hands VP8, VP9 and H.264 to Android's MediaCodec through a service in TAWC. Firefox and Zen do load and use such a plugin, but Firefox gives it one picture at a time, and pictures kept in flight are lost at the end of a video. On the Lenovo tablet (MT8797) the hardware decoder then costs more CPU than FFmpeg at 720p30 (18.5 to 25.1 against 13.1 to 16.9 million cycles per picture) and falls behind at 1080p30. A high operating rate keeps pace, but holds every CPU cluster at a high clock and costs 1.8 times FFmpeg's cycles or more. These are system-wide estimates from one run each, plugged in; battery drain was not measured. The S23 and encoding for calls: [video.md](video.md).

What would have to change: a way into Firefox that allows several pictures in flight and hands out the last ones when a video ends. With 4 in flight the same decoder managed 62 to 121 pictures per second at 720p and 1080p. The CPU cost has to be measured again then: MediaCodec's own threads and the codec service cost CPU in any case. A plugin also needs its own software fallback, since Firefox has none for a plugin that fails, and `media.gmp.decoder.preferred` must never be set without the plugin.
