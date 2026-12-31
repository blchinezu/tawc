# Building TAWC

> **Source of truth for build dependencies and the fresh-system build flow.**
> Keep this file in sync with the `scripts/build-*.sh` scripts and Gradle config.
> Whenever you add or change a build-time dep — host package, vendored
> repo, env var, toolchain version — update this doc in the same change.
> AGENTS.md instructs agents to consult and update this file when building.

This doc describes building on a Linux x86_64 host. macOS/Windows are not
supported as build hosts; nothing is fundamentally portable-hostile, just
untested.

## Quick reference

```bash
# One-time: install host deps (see "Host packages" below)

# Each iteration:
scripts/build-app.sh
```

Vendored git repos listed in `deps/deps.list` are auto-cloned by their
respective build/setup scripts on first invocation - no manual clone step
is needed. Gradle drives those scripts ahead of APK assembly, so a fresh
clone goes straight to `scripts/build-app.sh`. To force a component rebuild by
hand, use the matching script under `scripts/` or `tawcroot/build.sh`.

The result is `app/build/outputs/apk/debug/app-debug.apk`. Install
and launch as documented in AGENTS.md's Common Commands.

## Docker build

`scripts/docker/build-apk.sh [build-app.sh args]` builds the debug APK in a Debian trixie container instead of on the host; the host needs only Docker. Without arguments it passes `--abi=arm64-v8a --no-mesa` (the release graphics set, no Mesa/gfxstream sysroots). The image (`scripts/docker/Dockerfile`, ~1.6 GB) holds just the "Host packages" apt set below, minus `rustup`. On first run `scripts/docker/inside.sh` installs Android cmdline-tools, the SDK platform, build-tools and the pinned NDK (accepting the SDK licenses), rustup with the `rust-toolchain.toml` toolchain, and cargo-ndk into the container's `$HOME`, bind-mounted from `tmp/docker-home/`; later runs reuse them. The repo is mounted at its host path and the container runs as the host uid, so outputs and deps land in the repo owned by the host user, exactly as a host build would leave them. The debug signing key lives in `tmp/docker-home/.android/`; keep it so later builds install over earlier ones. Reclaim the space with `rm -rf tmp/docker-home && docker rmi tawc-build`. For a debug APK with the `libhybris-zink` backend (the per-program Zink trial, notes/libhybris-zink.md) pass `--abi=arm64-v8a --no-gfxstream`; the image also carries Mesa's build tools (`flex`, Python `mako`, `yaml`, `packaging`) for that.

`scripts/docker/build-apk.sh --release --version X.Y.Z --name some-feature [build-release-apk.sh args]` runs `scripts/build-release-apk.sh` in the same container instead: a `me.phie.tawc` release APK signed with a locally held key, for a personal build that replaces the official app (it can't update a maintainer-signed install; uninstall that first, which deletes its distros). Create the key once with `scripts/docker/new-release-key.sh`: `signing/tawc-release.jks` plus its generated password in `signing/tawc-release.pass` (both mode 600, gitignored; back them up, every later build must use the same key). The wrapper reads the password file unless `KEYSTORE_PASS` is set, and `KEYSTORE_PATH` overrides the key (it must be inside the repo, the only host dir the container sees). Every such release takes its own version, above all of those recorded in `signing/releases.txt` (the wrapper refuses anything else and appends the new one after a successful build). `TAWC_LOCAL_VERSION` (`X.Y.Z-some-feature`) makes the app's `versionName` `X.Y.Z-some-feature-v<upstream>` (shown in Settings, About and in Android's app info), while `versionCode` stays upstream's, so these builds install over each other. Output: `app/build/outputs/apk/release/tawc-vX.Y.Z-some-feature-v<upstream>.apk`, copied to the repo root. This is not the release process in [release.md](release.md), whose APKs come from the F-Droid rig. These builds have the Zink backend (`TAWC_RELEASE_GRAPHICS`, `libhybris,libhybris-zink,cpu` unless set otherwise, since 1.54.1; before, it had to be put in front of the command, and 1.53.2 to 1.54.0 lack Zink because it wasn't).

For a build that is only tried out, `--no-lint` skips Android's release lint (`lintVital`), about 40 of the 100 s that follow the native parts; everything that goes into the APK is byte for byte the same (compared 2026-12-23). Leave it out for an APK that gets published. A larger Gradle heap (4 GB instead of 2) doesn't make R8 or lint faster. Containers that run at the same time each need a Gradle home of their own (`-v DIR:/home/builder/.gradle`): Gradle's cache locks don't work between containers, and the second one fails after a minute with "Timeout waiting to lock journal cache".

`scripts/docker/run.sh COMMAND...` runs any command in that container, from the repo root: Gradle tasks (`scripts/docker/run.sh ./gradlew :app:testDebugUnitTest`), the compositor's unit tests ([testing.md](testing.md) "Unit tests on the PC"), or tawcroot's tests when the host compiler is too old for `-std=c23` (`scripts/docker/run.sh tawcroot/test.sh --host`). It raises the open file limit: Docker's default soft limit of 1024 is below `TAWCROOT_RESERVED_FD_BASE` + 128, and eleven fd tests fail under it. For the device run, build there (`tawcroot/build.sh --abi=aarch64 --testhost --tests`) and run `tawcroot/test.sh --device --no-build` on the host, where adb is.

## Host packages

### Always required

| Component | Arch (`pacman -S`)                                     | Debian/Ubuntu (`apt install`)                        |
|-----------|--------------------------------------------------------|------------------------------------------------------|
| JDK 21    | `jdk21-openjdk`                                        | `openjdk-21-jdk`                                     |
| Rust      | `rustup` — the version is pinned by `rust-toolchain.toml` at the repo root (currently 1.93.0), so rustup installs it on first build; no `rustup default` needed | `rustup` (a real Debian/Ubuntu package since trixie; rustup.rs works too) |
| Rust Android targets (`error[E0463]: can't find crate for \`core\`` if missing) | Both Android targets are listed in `rust-toolchain.toml`, so rustup adds them automatically. Manually: `rustup target add aarch64-linux-android` (add `x86_64-linux-android` for emulator builds). The kumquat server is a Cargo dep of the compositor crate (`target_os="android"`-gated), so the same target also covers the gfxstream-bridge build; no extra toolchain. | same |
| Rust glibc targets (`build-mesa-gfxstream.sh` cross-builds Mesa's gfxstream-vk Rust pieces) | `rustup target add aarch64-unknown-linux-gnu` (and `rustup target add x86_64-unknown-linux-gnu` for the emulator bridge) | same |
| `bindgen` (Mesa's gfxstream-vk meson Rust bindings) | `cargo install bindgen-cli` | same |
| Cargo NDK (cargo subcommand — `cargo build` will fail with `error: no such command: ndk` if missing) | `cargo install cargo-ndk --version 4.1.2 --locked` (known-good; `cargo install cargo-ndk` for latest) | same |
| Android SDK + NDK | install Android Studio, or use `sdkmanager` directly. Android platform API 36 is required by `compileSdk`; NDK version pinned in `app/build.gradle.kts` (currently 27.2.12479018). The SDK's `cmdline-tools` (for `apkanalyzer`, used by `scripts/check-no-dev-code.sh` on the release APK) and `build-tools` (zipalign/apksigner/aapt2) are both needed for `scripts/build-release-apk.sh`. | same |
| Build basics | `base-devel`                                        | `build-essential pkg-config curl libarchive-tools`   |
| Meson + Ninja (libxkbcommon) | `meson ninja`                            | `meson ninja-build`                                  |
| `bison` (libxkbcommon's meson build and xkbcomp's `AC_PROG_YACC`) | in `base-devel`         | `bison`                                              |
| Wayland host tools (libhybris cross-build) | `wayland wayland-protocols` | `libwayland-dev libwayland-egl-backend-dev wayland-protocols` (Arch's `wayland` carries `wayland-egl-backend.h`; Debian splits it out, and libhybris's wayland EGL platform includes it) |
| Host sysroot + test app builds | `curl libarchive wayland` | `curl libarchive-tools libwayland-dev` |
| Autotools (libhybris cross-build) | `autoconf automake libtool` | `autoconf automake libtool libtool-bin` (Debian ships the `libtool` binary itself in `libtool-bin`, and `build-libhybris.sh`/`build-xwayland.sh` check for it) |
| `ltdl.m4` autoconf macros (libffi's `LT_SYS_SYMBOL_USCORE`, in the Xwayland dep chain) | in `libtool` | `libltdl-dev`                                        |
| Vulkan headers (libhybris cross-build) | `vulkan-headers`        | `libvulkan-dev`                                      |
| PipeWire headers (`tawc-share`, screen sharing; `tawc-audio`, sound) | `libpipewire` | `libpipewire-0.3-dev` (headers and pkg-config files only; `screenshare/build.sh` and `audiobridge/build.sh` link against a stub) |
| X11/xcb headers (libhybris's X11 EGL platform, `eglplatform_x11.so`) | `libx11 libxcb`   | `libx11-dev libx11-xcb-dev libxcb1-dev`              |
| GTK 3 headers (`im-tawc.so`, the X11 on-screen keyboard; `libtawc-lists.so` uses the GLib headers that come with them) | `gtk3` | `libgtk-3-dev` (headers and pkg-config files only; `imtawc/build.sh` links against stubs) |
| `patchelf` (libhybris GL shims) | `patchelf`                  | `patchelf`                                           |
| `file` (libhybris build verify step) | `file`                 | `file`                                               |
| nginx (dev-time mirror cache, optional) | `nginx`                       | `nginx`                                              |
| QEMU + KVM with nested virtualization (release builds: the F-Droid rig) | `qemu-system-x86 qemu-img` | `qemu-system-x86 qemu-utils` |
| `apksigcopier` (release signing check) | `apksigcopier`             | `apksigcopier`                                       |

On a clean Debian trixie the whole set is one line — the same set the
F-Droid recipe installs, verified by building a release APK from scratch
in a container with none of it preinstalled:

```bash
apt install git openjdk-21-jdk rustup build-essential make pkg-config curl gawk \
    libarchive-tools file meson ninja-build bison autoconf automake libtool \
    libtool-bin libltdl-dev perl python3 python3-libxml2 xsltproc libexpat1-dev \
    libwayland-dev libwayland-bin libwayland-egl-backend-dev wayland-protocols \
    libpipewire-0.3-dev libvulkan-dev patchelf libx11-dev libx11-xcb-dev libxcb1-dev \
    libgtk-3-dev gcc-aarch64-linux-gnu g++-aarch64-linux-gnu \
    binutils-aarch64-linux-gnu libc6-arm64-cross linux-libc-dev-arm64-cross
cargo install cargo-ndk --version 4.1.2 --locked
```

Three of those are easy to miss when the packaging differs from Arch's,
and each one fails deep into a cross-build rather than up front:
`bison` and `libtool-bin` (Arch folds both into `base-devel`),
`libwayland-egl-backend-dev` and `libltdl-dev` (Arch keeps both inside
`wayland` and `libtool`), and the `-dev` split for X11/xcb, which Arch
does not have at all.

That line covers the `libhybris,cpu` graphics set. The gfxstream and libhybris-zink backends additionally need the Mesa/sysroot tooling described below, and Mesa itself wants `flex` and Python's `mako`, `yaml` and `packaging` (Debian `flex python3-mako python3-yaml python3-packaging`, Arch `flex python-mako python-yaml python-packaging`; the Docker image has them); gfxstream also needs `bindgen`. `proot` builds its own talloc.

JDK 26 is **not** supported for running this Gradle build — Gradle 8.12's
embedded Kotlin stack crashes while parsing Java version `26.0.1`. The repo
pins the Gradle daemon to Java 21 in `gradle/gradle-daemon-jvm.properties`, so
direct `./gradlew ...` works when a JDK 21 install is available even if the
shell's default `java` is newer.

`nginx` is only needed for the dev-time install caching proxy
(`scripts/cache-proxy.sh`, see notes/cache-proxy.md). Skip if you
don't iterate on installs.

QEMU and `apksigcopier` are only needed to cut a release or test the
F-Droid recipe — see "F-Droid buildserver rig" below. Skip for ordinary
dev builds. Release signing also needs build-tools 35 or newer, for
`apksigner --alignment-preserved`.

### aarch64 glibc cross-toolchain (libhybris)

Also builds the guest helpers `screenshare/build.sh` (`tawc-share`), `audiobridge/build.sh` (`tawc-audio`, the Gradle task `buildAudioHelper`), `vkredirect/build.sh` (`libtawc-vkredirect.so`, the Gradle task `buildVkRedirect`; libc only), `imtawc/build.sh` (`im-tawc.so`, the Gradle task `buildImTawc`; the host GTK 3 and Wayland headers plus `wayland-scanner`, linked against stubs) and `gtk4lists/build.sh` (`libtawc-lists.so`, the Gradle task `buildGtk4Lists`; GLib headers, stubs).

| Distro | Packages |
|--------|----------|
| Arch   | `aarch64-linux-gnu-gcc aarch64-linux-gnu-binutils aarch64-linux-gnu-glibc aarch64-linux-gnu-linux-api-headers` |
| Debian/Ubuntu | `gcc-aarch64-linux-gnu g++-aarch64-linux-gnu binutils-aarch64-linux-gnu libc6-arm64-cross linux-libc-dev-arm64-cross` |
| Fedora | `gcc-aarch64-linux-gnu binutils-aarch64-linux-gnu glibc-aarch64-linux-gnu` |

The toolchain produces aarch64 **glibc** binaries. We do **not** use the
NDK for libhybris because libhybris is glibc-side by design (its
`hooks.c` exports glibc-shaped symbols and is loaded by glibc Wayland
clients inside the chroot — see `notes/gpu-strategy.md`). The NDK
targets bionic and is the wrong toolchain.

For the rest of our native build (the Rust compositor, libxkbcommon),
the NDK is correct and we keep using it.

### x86_64 glibc compiler (mesa-gfxstream for the emulator)

`scripts/build-mesa-gfxstream.sh --abi=x86_64` cross-builds the
chroot-side gfxstream Vulkan ICD for the AVD's x86_64 rootfs. Since
the build host is also x86_64-glibc, this is technically a "native"
build — the system `gcc`/`g++` (Arch: `base-devel`; Debian/Ubuntu:
`build-essential`; Fedora: `gcc gcc-c++`) is the right compiler. The
script prefers the triple-prefixed names (`x86_64-linux-gnu-gcc`,
which Debian ships by default) when present and falls back to plain
`gcc` otherwise. No separate cross-toolchain is needed.

### Host sysroots (per-ABI)

Both `--abi=aarch64` and `--abi=x86_64` cross-builds of
`build-mesa-gfxstream.sh` link `libvulkan_gfxstream.so` against a
small distro sysroot under `build/sysroots/<distro>-<arch>/`. The
canonical builder is:

```bash
scripts/build-host-sysroot.sh --abi=aarch64 --distro=arch --profile=prod
scripts/build-host-sysroot.sh --abi=x86_64 --distro=arch --profile=prod
```

`build-mesa-gfxstream.sh` runs this automatically when its production
sysroot is missing or lacks Mesa's required Wayland protocol XMLs.
`tests/apps/Makefile` uses the same script with `--profile=full`, which
pulls the Cairo/Wayland/X11 header and pkg-config closure needed to
build test clients on the host. There is no device-rootfs sysroot pull
path anymore.

Default distro is Arch (`TAWC_SYSROOT_DISTRO=arch`). `void` support uses
`xbps-install` when that host tool is available. The builder keeps a
compatibility link at `build/<arch>-sysroot` for older build consumers.
For non-production profiles (`--profile=full`, used by test apps), distro
package downloads go through the dev mirror cache by default
(`http://127.0.0.1:8080/proxy/`); run `scripts/cache-proxy.sh run` first
or set `TAWC_MIRROR_PROXY` explicitly. Pacman repo databases are fetched
directly on each sysroot build so stale cached metadata cannot reference
package archives that have already rolled off the mirror.

## Environment variables

Gradle needs an Android SDK location. Set one of:

- repo-local `local.properties` with `sdk.dir=/path/to/Android/Sdk`
- `ANDROID_HOME=/path/to/Android/Sdk`
- `ANDROID_SDK_ROOT=/path/to/Android/Sdk`

`local.properties` is gitignored because the path is host-specific. On this
dev machine it is:

```properties
sdk.dir=/home/ai/Android/Sdk
```

```bash
export JAVA_HOME=/usr/lib/jvm/java-21-openjdk
export ANDROID_HOME=$HOME/Android/Sdk
export ANDROID_NDK_HOME=$ANDROID_HOME/ndk/27.2.12479018
```

`scripts/build-app.sh` sets `JAVA_HOME` and `ANDROID_HOME` to the defaults
above when they are unset. `ANDROID_NDK_HOME` is auto-detected by
`scripts/build-libxkbcommon.sh`
(it falls back to `$ANDROID_HOME/ndk/<latest>`). Direct `./gradlew` invocations
use the repo's Gradle daemon JVM pin and require JDK 21 to be installed.

`SOURCE_DATE_EPOCH` is exported onto every Gradle `Exec` task (so every
native build script and cargo run inherits it) for reproducible release
builds. `scripts/lib/repro.sh` is the single source of truth: it derives
the epoch from HEAD's commit time (0 outside a git checkout), and its
`repro_tar` wrapper packs the asset tars with fixed entry order, owner,
modes and mtime. Gradle reads both back via `scripts/lib/repro.sh
--epoch` / `--tar-args`. Set `SOURCE_DATE_EPOCH` yourself to override.
See [reproducible-builds.md](reproducible-builds.md).

## Vendored repos

All gitignored. The pinned commit + repo URL for every vendored git dep
lives in **[`deps/deps.list`](../deps/deps.list)** — single source
of truth. Build scripts source `scripts/lib/deps.sh` and call
`dep_ensure <name>`, which clones if missing and **errors loudly** if
the existing checkout is at the wrong commit (uncommitted edits are
silently tolerated as long as HEAD matches the pin).

On top of that, any `dep_ensure`/`dep_apply_patches` call first verifies *every* existing checkout against its pin (missing checkouts are skipped: they're cloned on demand), so a build that touches one dep fails on drift in any other. Gradle builds also run `scripts/ensure-deps.sh --verify-all` via the never-up-to-date root `verifyDeps` task, ahead of every module's `preBuild` and of every dep-consuming task, which catches drift even when all of those are up to date, including a termux-derived module built alone. `settings.gradle.kts` ensures `termux-app` through `providers.exec`, which would keep that check alive under Gradle's configuration cache; the cache is not turned on.

**A dep's change rebuilds what uses it, nothing else.** Every dep-artifact Gradle task (`buildLibhybris`, `buildXwayland*`, …) names its own deps with `usesDeps("<name|dest-prefix/>", ...)` in `app/build.gradle.kts`. That makes the output of `scripts/ensure-deps.sh --tree-state` for them (pin, HEAD and a hash of tracked-file edits) an input, so a moved pin, a local edit in a dep tree and its later discard by `update-deps.sh` rebuild the artifact, while the other tasks stay up to date; never use the whole `deps.list` as a task input (one moved pin then rebuilds everything native, about 5 minutes). The list can't go stale unnoticed: `usesDeps` passes it to the script as `TAWC_DECLARED_DEPS`, and `dep_ensure`/`dep_apply_patches` refuse a dep that isn't on it. A missing checkout fingerprints as "clean at pin" (what a fresh clone produces), so deleting a drifted checkout also triggers a rebuild. Untracked files are deliberately not fingerprinted: they survive `dep_reset`, so they can't be silently discarded; when iterating on one, run the build script directly. Expect one extra (script-incremental) task re-run after a build that itself rewrites tracked dep files (patch-set change, first autotools regen); the fingerprint settles on the next build. A change of `scripts/lib/deps.sh` still rebuilds every dep artifact once.

`update-deps.sh` additionally `git clean -fdx`s a checkout when its pin
actually moves, so stale in-tree configure state (and untracked WIP)
doesn't leak across commits; a same-pin reset leaves untracked files
alone.

**Fetching everything up front.** `scripts/fetch-release-deps.sh` clones
every dep the release configuration builds (30 git trees plus the libmd
tarball, via `scripts/build-xwayland.sh --fetch-only`) without building
anything. With `--offline` it then creates `deps/.offline`, and from
then on `dep_ensure`/`dep_fetch_tarball` fail instead of fetching. The
F-Droid recipe runs exactly that in `prebuild`, because fdroidserver
scans the source tree right after prebuild and never sees what the
build clones later; the marker turns a dep missing from the script into
a build failure rather than an unscanned clone. A new release-build dep
therefore goes in that script too — the rig's verify mode
(`scripts/fdroid/build.sh verify`) is what catches it.
Delete `deps/.offline` if one ever ends up in a dev checkout.

| Path                                  | Used by                                       |
|---------------------------------------|-----------------------------------------------|
| `./deps/libhybris/`                        | `scripts/build-libhybris.sh`              |
| `./deps/android-headers/`                  | `scripts/build-libhybris.sh`              |
| `./deps/libxkbcommon/`                     | `scripts/build-libxkbcommon.sh`                   |
| `./deps/proot/` (+ `./deps/proot-deps/talloc-*` tarball) | `scripts/build-proot.sh`                |
| `./deps/cleat/`                            | `tawcroot/build.sh` (host + device test runners) |
| `./deps/termux-app/`                       | Gradle included projects `:terminal-emulator` + `:terminal-view` (in-app terminal; ensured at settings-evaluation time by `settings.gradle.kts`) |
| `./deps/xwayland-src/<lib>/` (~22 repos)   | `scripts/build-xwayland.sh`               |
| `./compositor/deps/smithay/`          | Rust compositor (`scripts/ensure-deps.sh smithay`; consumed via `[patch.crates-io]` path in `compositor/Cargo.toml`) |
| `./deps/mesa/`                             | `scripts/build-mesa-gfxstream.sh` (gfxstream-vk and Mesa-Zink assets) |
| `./deps/gfxstream/`                        | `scripts/build-gfxstream-backend.sh`      |
| `./compositor/deps/rutabaga_gfx/`          | `scripts/ensure-deps.sh --patches rutabaga_gfx deps/rutabaga-patches/rutabaga_gfx`; Rust compositor kumquat server dep |
| `./deps/openssh-portable/`                 | `remote/sftp-server/build.sh` (remote access sftp-server) |
| `./deps/ZeroTierOne/`                      | `zerotier/build.rs` (C++ core compiled into the compositor .so; `setupZeroTier` Gradle task runs `scripts/ensure-deps.sh zerotier`) |

Two tarball deps (`talloc`, `libmd`) are *not* in `deps.list` — they
ship as release tarballs, not git repos, so their pin is a
version + sha256 pair in the build script itself:

| Dep     | Pinned in                    | Variables                              |
|---------|------------------------------|----------------------------------------|
| `libmd` | `scripts/build-xwayland.sh`  | `LIBMD_VERSION`, `LIBMD_SHA256`        |
| `talloc`| `scripts/build-proot.sh`     | `TALLOC_VERSION`, `TALLOC_SHA256`      |

Both go through `dep_fetch_tarball <url> <sha256> <dest>` from
`scripts/lib/deps.sh`, which downloads when the file is absent and
verifies the hash every time — so a truncated or tampered cached
download fails as loudly as a fresh bad one. To bump either, change the
version and the hash together; the mismatch error tells you the hash it
actually got.

The *extracts* are still not re-verified after unpacking: hand edits or
corruption in a `talloc-*`/`libmd` tree are invisible until the next
version bump (accepted — delete the extract to force a clean re-fetch).

### Bumping a dep

1. `cd <dep>; git checkout <new commit>; iterate; (push if needed)`
2. Edit `deps/deps.list` — bump the commit column.
3. On every checkout that needs to follow: `scripts/update-deps.sh`
   (or `scripts/update-deps.sh <name>` for a subset). This is the only
   command that mutates dep checkouts behind your back.

If you bumped commits but forgot to update `deps.list` (or the other
way round), the next build fails with a clear "dep is at the wrong
commit" error. There is intentionally no auto-update — silent drift
is what this whole system exists to prevent.

Vendoring (rather than fetching at build time) follows the same pattern
across all our cross-builds: deterministic builds, offline-capable,
no surprise tarball changes between runs.

## Per-component build instructions

Gradle invokes every cross-build below automatically before assembling
the APK — `scripts/build-app.sh` from a fresh clone is enough.
Run the standalone scripts only when iterating on the component itself
(faster than a full Gradle round-trip).

### debootstrap (asset tar, no compilation)

`deps/debootstrap` (upstream salsa.debian.org, pinned in
`deps/deps.list`) is packed verbatim — entry script, `functions`,
`scripts/` with symlinks preserved — into
`app/build/generated/tawc-assets/debootstrap/debootstrap/debootstrap.tar`
by the `packDebootstrap` Gradle task. No host deps beyond `tar`.
Consumed at runtime by the Debian *packages* bootstrap flavor
(notes/installation.md "Bootstrap flavors"), which extracts it into the
per-install bootstrap workspace.

The generated dir is registered as an assets srcDir only on the build
types that ship the packages flavor — debug by default, never release
— so a production APK carries no debootstrap, and the pack task (plus
the `deps/debootstrap` checkout it needs) is skipped entirely when no
variant wants it. `-PtawcBootstrapPackages=true|false` overrides both
build types; see [installation.md](installation.md) "Bootstrap
flavors". Bump the pin deliberately via
`scripts/update-deps.sh debootstrap` and re-run the on-device packages
install afterwards — debootstrap is unpatched by design; if a local
patch ever becomes necessary, fork like libhybris rather than sedding
at build time.

### libxkbcommon (static .a → linked into compositor)

Cross-built once per ABI. NDK clang against bionic.

```bash
scripts/build-libxkbcommon.sh                  # aarch64 (default)
scripts/build-libxkbcommon.sh --abi=x86_64     # emulator
scripts/build-libxkbcommon.sh --abi=both
scripts/build-libxkbcommon.sh --clean          # wipe builddir(s)
```

Output: `deps/libxkbcommon/builddir{,-x86_64}/libxkbcommon.a`. Linked into
`libcompositor.so` via `compositor/build.rs`.

### libhybris (shared .so set → ships in APK as asset)

Cross-built once. aarch64-linux-gnu-gcc against glibc.

```bash
scripts/build-libhybris.sh           # incremental; a changed Makefile.am or configure.ac reconfigures
scripts/build-libhybris.sh --clean   # distclean + rebuild
```

Output: `build/libhybris-aarch64/install/usr/lib/hybris/`, the
on-device install layout (`libhybris-common.so{,.1,.1.0.0}`,
`libEGL.so{,.1,.1.0.0}`, `libGLESv2.so{,.2,.2.0.0}`,
`libGLESv1_CM.so{,.1,.1.0.1}`, `libvulkan.so{,.1,.1.2.183}`,
`libsync.so{,.2,.2.0.0}`, plus the `libhybris/` plugin tree and
`libhybris/linker/q.so` for the Android 10+ bionic linker, and the
generated `gl-shims/` directory). `scripts/build-libhybris.sh` configures
`--prefix=/usr/lib/hybris --libdir=/usr/lib/hybris`, so libhybris's
RUNPATH, plugin dirs, and linker plugin dir already match the rootfs
copy location. No `HYBRIS_*_DIR` env overrides are needed.

The build is in-tree (`builddir == sourcedir`) because some libhybris
subdirs reference wayland-scanner-generated headers via `-I`s that
only resolve when builddir == srcdir. `--clean` runs `make distclean`
on the source tree.

Bundled into the APK by the Gradle `packLibhybris` task as
`app/src/main/assets/libhybris/arm64-v8a.tar`. Extracted at
first compositor start by `CompositorService.ensureLibhybrisExtracted`,
then exposed in each rootfs at `/usr/lib/hybris/` — bound RO under
tawcroot, copied by `TawcInstaller`/`LibhybrisInstallProvider` under
proot/chroot (at install time and on first app start after an APK
upgrade).
End-to-end automatic — no manual steps after `scripts/build-app.sh`.

The build script strips debug data from the installed files (10.8 to 3.0 MB) but keeps the symbols, for crash reports. For a debugger, use the unstripped `.libs/` in the source tree.

#### Why the cross-compile and not the NDK

libhybris is loaded by glibc Wayland clients in the chroot. Its
`hooks.c` exports glibc-shaped wrappers (e.g. `__sprintf_chk`,
`pthread_attr_setstackaddr`, `valloc`) for the bionic vendor blobs
it loads via its embedded Android linker (`libhybris/linker/q.so`).
Building with the NDK produces a bionic-linked binary that no glibc
client can `dlopen` — the spike that uncovered this is not worth
redoing; use the glibc cross-toolchain.

#### Why a `-idirafter` hack appears in the build script

`server_wlegl.cpp` includes `<wayland-server.h>` unconditionally
(even when `--disable-wayland_serverside_buffers` is set), so the
wayland include dir has to be on the compiler's search path globally.
We add it via `-idirafter` rather than `-I` because `-I/usr/include`
shadows the cross-glibc's `stdint.h` with the host x86_64 version,
and host `bits/wordsize.h` gates LP64 on `__x86_64__` being defined
— compiling for aarch64 then collapses `uintptr_t` to `unsigned int`
(32-bit) and fails build with cast-precision errors. `-idirafter`
keeps wayland headers findable while letting the cross-glibc's
`stdint.h` win.

#### Why `--no-as-needed` is baked into `CC`/`CXX`

Debian's gcc (the F-Droid image, so every release APK) links with
`--as-needed` by default; Arch's cross gcc doesn't. Under it the GL
shims lost their `DT_NEEDED` on `libGLESv2_hybris.so`, so
`libGL.so.1`/`libGLESv2.so.2` exported no GL symbols and every GTK app
and Firefox crashed (v4 release candidate). It has to be in `CC`/`CXX`:
libtool places `LDFLAGS` after the libraries, too late to apply. When
comparing a container build against a local one, diff `readelf -d`
`NEEDED` lists across the libhybris tar first.

#### Why we skip `common/{mm,n,o}` linker subdirs

`common/Makefile.am` builds four bionic-linker plugin variants
(`mm`/`n`/`o`/`q`) corresponding to Android 6/7/8/10. We target
Android 10+ (matches our `minSdk=29`), so libhybris will only ever
load `q` at runtime. The legacy `mm` plugin doesn't compile clean
under gcc 15 (a `format string` mismatch the upstream code never
fixed); skipping it avoids the build break in code we don't ship.
The build script invokes `make` per-subdir to control this.

### libvulkan_gfxstream.so (Mesa gfxstream-vk → ships in APK as asset, gfxstream-bridge GPU path)

Cross-built once per enabled ABI. `aarch64` uses the same
`aarch64-linux-gnu` toolchain as libhybris; `x86_64` uses the host
glibc compiler. Builds with `-Dvirtgpu_kumquat=true` enabled — Mesa
patches in `deps/mesa-patches/mesa/` add a meson option that
sidesteps the in-tree Rust subproject build (which doesn't
cross-compile cleanly) by linking to a separately-cargo-built
`libvirtgpu_kumquat_ffi.a` via pkg-config. Output .so is ~7MB.

Pre-req: make sure the host sysroot exists. The Mesa build script does
this automatically, but the standalone command is:

```bash
scripts/build-host-sysroot.sh --abi=aarch64 --profile=prod
scripts/build-mesa-gfxstream.sh
scripts/build-mesa-gfxstream.sh --abi=x86_64
scripts/build-mesa-gfxstream.sh --clean   # wipe builddir
```

Output: `build/mesa-<arch>/install/usr/lib/gfxstream/libvulkan_gfxstream.so`
+ `.../gfxstream_vk_icd.<arch>.json` (co-located, no separate
`share/vulkan/icd.d/` - `VK_ICD_FILENAMES` points at it explicitly).
Bundled into the APK by Gradle's `packMesaGfxstream<Abi>` and exposed
in every rootfs at `/usr/lib/gfxstream/` (tawcroot RO bind;
`BridgeInstallProvider` copy under proot/chroot). The same script also builds
the optional Mesa-Zink tarball consumed by `libhybris-zink` unless
Gradle passes `--no-zink` via `-PtawcGraphics=...`. Passing
`--no-gfxstream` builds only Mesa-Zink; passing both `--no-gfxstream`
and `--no-zink` is rejected because there is no Mesa output to build.
Mesa's `wayland-protocols` XML comes from the pinned
`deps/xwayland-src/wayland-protocols` checkout, not the host sysroot.
That keeps Mesa's generated protocol inputs in sync with the Mesa
source even when distro sysroot packages lag.

### Mesa-Zink (libhybris-zink asset)

Same script, second meson build (`build-<abi>-mesa-zink/`): Zink as the only Gallium driver, EGL/GLES/GL via glvnd, no LLVM or GLX, `-Dplatforms=x11,wayland -Degl-native-platform=x11 -Dxlib-lease=disabled`. Patches `06` to `10` in `deps/mesa-patches/mesa/` make it work without `/dev/dri` on Android (notes/libhybris-zink.md "Mesa patches"). The X11 EGL platform links libX11, libX11-xcb, libxcb, the xcb RandR/XFixes/SHM/DRI3/Present/Sync libs and libxshmfence: the script copies them from the prod sysroot for the link (with synthetic `.pc` files), so `build-host-sysroot.sh --profile=prod` now also installs `libx11 libxcb libxshmfence` (Arch; the Void set gets the `-devel` packages), and the script rebuilds a sysroot lacking `xcb/xcb.h`, `X11/Xlib-xcb.h` or `X11/xshmfence.h`, and reconfigures a Mesa-Zink builddir without `platform_x11.c`. At runtime the guest's own Mesa EGL packages provide those libs. Output: `build/mesa-<arch>/install/usr/lib/mesa-zink-<cpu>.tar`, packed by Gradle's `packMesaZink<Abi>` when `libhybris-zink` is in `-PtawcGraphics`.

### Xwayland (binary + libs → ships in APK as asset)

Cross-built per APK ABI. NDK clang against bionic — same toolchain as
the Rust compositor. APK builds include it by default for every enabled
ABI; pass `-PtawcXwayland=false` to Gradle or
`--no-xwayland` to `scripts/build-app.sh` / `scripts/app-build-install.sh`
to skip building, packaging, extracting, and spawning it.

```bash
scripts/build-xwayland.sh           # incremental
scripts/build-xwayland.sh --abi=x86_64
scripts/build-xwayland.sh --clean   # wipe install + builddirs
scripts/build-xwayland.sh --only=libx11   # rebuild one stage
```

Output: `build/xwayland-<abi>/install/{bin/Xwayland,bin/xkbcomp,lib,share}`.
Gradle's `stageXwaylandJniLibs<Abi>` task copies the binaries + `.so` deps
into `app/src/main/jniLibs/<abi>/lib*.so` (so untrusted_app can
exec them out of `nativeLibraryDir`).
`CompositorService.ensureXwaylandExtracted` lays down
`<filesDir>/xwayland/bin/{Xwayland,xkbcomp}` symlinks
into `nativeLibraryDir`. The XKB data is the compositor's ("Vendored xkb data" below).

Host packages (in addition to the always-required set above): `perl`
(needed by xorgproto/libxcb/font-util autotools macros), expat
headers (`expat` / `libexpat1-dev`, for the native wayland-scanner
below), and libltdl's autoconf macros (`libtool` / `libltdl-dev`, for
libffi's `LT_SYS_SYMBOL_USCORE`). Everything else (meson, ninja, autoconf, automake, libtool,
pkg-config, python3) is already required for libhybris.

The build does **not** use the host's `wayland-scanner`. The
`wayland-scanner` stage builds it from our own pinned libwayland tree
into `build/xwayland-<abi>/native/`, and `native.ini` (a meson native
machine file, generated next to `android-cross.ini`) puts that prefix
ahead of the host pkg-config path so every `native: true` scanner
lookup resolves there. This is not just tidiness: libwayland's own
cross build does `dependency('wayland-scanner', native: true, version:
meson.project_version())`, and meson reads a bare `version:` as `==`,
so a host wayland package that differs from our pin at all — e.g. host
1.26.0 vs pinned 1.25.0 — fails the build outright. Bumping the pin to
chase the host is not a fix; the next host upgrade (or any builder on
an older distro) breaks it again.

Bionic-built (NDK), not glibc — see `notes/xwayland.md` "Why bionic"
for the rationale and the "Glibc alternative" section for the V4
toolchain swap that we tried and reverted.

### Rust compositor (.so → bundled in APK by Gradle)

NDK clang against bionic, via `cargo-ndk`. Invoked by Gradle
automatically; no separate command needed.

`cargo-ndk` is a cargo subcommand that has to be installed once per
user (`cargo install cargo-ndk` — also listed in the Host packages
table). Without it, the Rust build fails with `error: no such command:
ndk`.

```bash
# Manual invocation (Gradle does this for you):
cd compositor && \
    cargo ndk --target arm64-v8a --platform 29 -- build --release
```

The compositor links the `remote/` crate (`tawc_remote`, remote access;
see [remote-access.md](remote-access.md)) as a path dependency, so
`remote/src` and `remote/Cargo.toml` are inputs of
`buildRustLibrary<Abi>`, and its crates are pinned in
`compositor/Cargo.lock` like the rest (the F-Droid recipe needs nothing
extra). TLS is rustls with the `ring` backend only: `aws-lc-rs` would
need cmake under cargo-ndk. `remote/` keeps its own `Cargo.lock` for
host tests (`cd remote && cargo test`); unlike the compositor it builds
and tests on the host.

It also links `zerotier/` (`tawc_zerotier`, the embedded ZeroTier node; see [zerotier.md](zerotier.md)). Its `build.rs` compiles the ZeroTierOne core from `deps/ZeroTierOne` with the `cc` crate (C++17, the `CORE_OBJS` list from upstream's `objects.mk`) plus `zerotier/src/shim.cpp`, and on Android links libc++ statically (`c++_static`, `c++abi`) because release APKs don't ship `libc++_shared.so`. For arm64 it passes `-march=armv8-a+crypto`, as upstream does: without it the core's AES and GMAC code for these CPUs isn't compiled in. `zerotier/src/stubs/` comes first on the include path: its `prometheus/save_to_file.h` replaces the core's metrics-file writer, whose global instance otherwise starts a thread at library load that wakes every 10 ms for the life of the app. Like `remote/`, it builds and tests on the host with its own `Cargo.lock` (`cd zerotier && cargo test`; one test starts a real node, offline).

Release profile (`compositor/Cargo.toml`): link-time optimization over all crates with one codegen unit. It makes `libcompositor.so` 13.9 instead of 19.7 MB and the APK 1.2 MB smaller, no faster in the tablet's frame times (1.52.5 against 1.52.6, 2026-12-25), and a rebuild about two minutes longer. While iterating: `CARGO_PROFILE_RELEASE_LTO=off CARGO_PROFILE_RELEASE_CODEGEN_UNITS=16`.

### sftp-server (OpenSSH → ships in APK as jniLib)

Static bionic `sftp-server` for remote access sftp/scp, from the pinned
`openssh-portable` dep (a release tag: its generated `configure` is used,
no autotools needed). Needs only the NDK and `make`. The source is copied
into `build/sftp-server-<abi>/` so the checkout stays clean. Gradle's
`buildSftpServer<Abi>`; standalone:

```bash
remote/sftp-server/build.sh [--abi=aarch64|x86_64|both]
```

Output: `app/src/main/jniLibs/<abi>/libsftp-server.so`, installed into each
rootfs at `/usr/lib/tawc/sftp-server`. The bionic workarounds and the
passwd-lookup guard are in [remote-access.md](remote-access.md)
"sftp-server". configure is forced into cross mode with bionic's answers preset,
so the result does not depend on host binfmt
([reproducible-builds.md](reproducible-builds.md)).

### proot (Termux fork → ships in APK as jniLib)

Cross-built once per ABI. NDK clang against bionic. Output:
`app/src/main/jniLibs/<abi>/libproot.so` + `libproot-loader.so`.
Auto-invoked by Gradle's `buildProot<Abi>` task; standalone:

```bash
scripts/build-proot.sh                # current host's primary ABI
scripts/build-proot.sh --abi=both     # both Android ABIs
scripts/build-proot.sh --clean        # wipe and rebuild
```

See [proot.md](proot.md) for why we use Termux's fork.

### tawcroot (systrap proot replacement → ships in APK as jniLib)

Cross-built once per ABI. NDK clang, static non-PIE ET_EXEC,
`-nostdlib` freestanding (no bionic). Output:
`app/src/main/jniLibs/<abi>/libtawcroot.so`. Auto-invoked by
Gradle's `buildTawcroot<Abi>` task; standalone:

```bash
tawcroot/build.sh --abi=aarch64      # explicit Android ABI
tawcroot/build.sh --abi=both         # both Android ABIs
tawcroot/build.sh --abi=host         # native glibc, runs on dev box
tawcroot/build.sh --testhost         # also build testhost twin (no jniLibs staging)
tawcroot/build.sh --tests            # also build cleat runner + fixtures (no staging)
```

`build.sh` drives `tawcroot/Makefile` (GNU make, also in F-Droid's
buildserver image), which describes all ABIs; see
[tawcroot/build-and-install.md](tawcroot/build-and-install.md).
`OUT` and `EXTRA_CFLAGS` come from `build.sh`, never from the
environment's `OUT` or `MAKEFLAGS` (`EXTRA_CFLAGS` in the environment
is honoured but disables staging).
The host test build is sanitized: the cleat `tests` orchestrator gets
ASan+UBSan, the host `tawcroot`/`tawcroot-testhost` binaries get
trap-mode UBSan. Needs gcc's `libasan`/`libubsan` runtimes, which ship
with the same distro gcc packages listed above — no extra host package.
The NDK cross-builds (the shipped artifacts) are uninstrumented.

See [tawcroot](tawcroot/README.md) for the design.

### ando client (→ ships in APK as jniLib)

The guest-side client for the ando broker (`ando <cmd>` — run an
Android command from inside the rootfs; see [ando.md](ando.md)).
Single-file C, NDK clang `-static` against bionic's libc.a (static so
the tawcroot loader needs no `/system/bin/linker64` or per-distro
glibc). Output: `app/src/main/jniLibs/<abi>/libando.so`; installed
into each rootfs at `/usr/local/bin/ando` by `AndoInstallProvider`.
Auto-invoked by Gradle's `buildAndo<Abi>` task; standalone:

```bash
tawcroot/ando/build.sh --abi=aarch64
tawcroot/ando/build.sh --abi=x86_64
tawcroot/ando/build.sh --abi=both
```

### APK assembly

```bash
scripts/build-app.sh
```

Builds `arm64-v8a` by default, or `x86_64` when `ANDROID_SERIAL` or
`.tawctarget` points at an emulator. Use `--abi=arm64-v8a`,
`--abi=x86_64`, or `--abi=both` to override.

Invokes the Rust compositor build, copies its output into
`jniLibs/<abi>/`; applies Smithay setup and, when gfxstream is enabled,
rutabaga setup; cross-builds proot (when enabled) and tawcroot; builds
the gfxstream host backend for each enabled ABI only when the gfxstream
backend is enabled; builds/packs Mesa gfxstream-vk and/or Mesa-Zink
assets when their backends are enabled; builds/packs libhybris for
arm64; builds/packs Xwayland for arm64 unless `--no-xwayland` is passed;
then produces
`app/build/outputs/apk/debug/app-debug.apk`.
Everything the supported install/runtime paths need ships inside this
APK.

Graphics backend builds are controlled by Gradle's
`-PtawcGraphics=libhybris,libhybris-zink,gfxstream,cpu`, or by the
wrapper flags `--no-gfxstream` and `--no-mesa`. Disabling gfxstream
also disables the compositor crate's kumquat/gfxstream Cargo feature
and drops `libgfxstream_backend.so`; disabling both gfxstream and
libhybris-zink skips `scripts/build-mesa-gfxstream.sh` entirely.
`scripts/build-release-apk.sh` defaults to `libhybris,cpu` so
production APKs do not ship libhybris-zink or gfxstream/kumquat unless
`--graphics=...` or `TAWC_RELEASE_GRAPHICS` opts them back in.

`-PtawcAllFilesAccess=false` strips `MANAGE_EXTERNAL_STORAGE` from the
manifest (build-type overlay `app/src/overlays/no-all-files-access/`)
for distribution channels that can't carry it; the app hides the
external-binds UI when the permission is absent. See
[external-binds.md](external-binds.md).

#### 16 KB page alignment

Every jniLib must have ELF LOAD segments aligned to ≥16 KB, or it
won't load on 16 KB-page devices (Pixel dev option, newer hardware),
and Android 15+ shows an "App Compatibility" dialog on first launch.
NDK r27 still links at 4 KB by default (r28+ defaults to 16 KB), so
every NDK link passes `-Wl,-z,max-page-size=16384`: the Xwayland
meson/autotools flags, the gfxstream backend cross file, proot
(`LDFLAGS` + `LOADER_LDFLAGS`), tawcroot, ando, sftp-server, and
termux's `libtermux.so` (`APP_SUPPORT_FLEXIBLE_PAGE_SIZES` set from the
root `build.gradle.kts`). cargo-ndk output and `libc++_shared.so` are
already 16 KB, as is zstd-jni from 1.5.7-4 (1.5.7-13+ needs compileSdk
37, so it sits at 1.5.7-12). Guest-side assets (libhybris, Mesa) use GNU ld's 64 KB
aarch64 default.

`scripts/build-app.sh` ends with `scripts/check-elf-alignment.sh`,
which fails on any under-aligned lib in the APK. Incremental builds
can keep stale 4 KB libs; `--clean` the offending build script.
Libs are stored compressed and extracted (`useLegacyPackaging`), so
zip-level 16 KB alignment doesn't matter.

### F-Droid buildserver rig (release builds + recipe testing)

```bash
scripts/fdroid/build.sh verify    # build the working tree like F-Droid (1h+)
scripts/fdroid/build.sh release   # the APK a release ships
scripts/fdroid/vm.sh makebs|ssh|down|destroy
```

A local copy of F-Droid's production buildserver: a Debian trixie VM
(QEMU/KVM, 30 vCPUs, 40 GB) provisioned like their buildserver host,
which runs fdroidserver master's `makebuildserver` and then
`fdroid build --server` on fdroiddata's recipe in a nested libvirt
builder VM. Needs `/dev/kvm` with nested virtualization
(`/sys/module/kvm_*/parameters/nested` = 1 or Y), ~30 GB of disk at rest
(the builder box is stored twice, as vagrant-libvirt does) plus ~15 GB
during a build, and ~45 GB of free RAM while building. The first `build.sh` (or `vm.sh up`)
downloads Debian's cloud image and runs `makebs`, which takes an hour or
more. State, including logs, lives under `build/fdroid-vm/`. Details and
known deviations from production:
[reproducible-builds.md](reproducible-builds.md).

Modes (`reproduce` is in [reproducible-builds.md](reproducible-builds.md)):

- `verify` builds the working tree (dirty included, snapshotted as a
  commit object without touching any ref here). Use it to check the
  recipe still builds.
- `release` builds a clean tree and copies the result to
  `app/build/outputs/apk/release/me.phie.tawc_<version>-unsigned.apk`.
  Building it the way F-Droid does is what makes their independent
  rebuild of the tag come out byte-identical, so they can distribute the
  maintainer-signed APK. `scripts/fdroid/compare-apks.py A.apk B.apk`
  finds the differing entries when two builds don't match.

### The fdroiddata recipe

The recipe lives only upstream, at
`gitlab.com/fdroid/fdroiddata/-/blob/master/metadata/me.phie.tawc.yml`
(merged via !49349). `fdroid checkupdates` adds each `vN` tag as a copy
of the last `Builds` entry with new version fields, the tag's commit
hash, and `disable` cleared, so a release needs no recipe change unless
the build itself changes (new host package, prebuild step, NDK).
`scripts/fdroid/build.sh` reproduces that copy locally, so the rig always
builds F-Droid's current recipe.

Upstream uses `scandelete: deps`: anything the scanner flags under
`deps/` is deleted before the build rather than failing it. A dep bump
that adds a flagged file the build needs will break F-Droid's build (or
change its output) while dev builds stay fine; the rig catches it.
The scanner flags any `Cargo.toml` with no `Cargo.lock` in its own or a
parent directory as "dependency file without lock". The compositor's
path deps (smithay, rutabaga_gfx) are therefore checked out under
`compositor/deps/`, below `compositor/Cargo.lock`, which really does
lock them. Under the top-level `deps/` they were flagged, and
`scandelete: deps` deleted them and broke the Rust build. Keep any new
Cargo path dep there too.

Recipe changes go through an MR from the maintainer's fork
(`gitlab.com/sphi/fdroiddata`). Run `fdroid rewritemeta me.phie.tawc`
first (`scripts/fdroid/vm.sh ssh` has fdroidserver on PATH); their CI enforces canonical formatting.
Two traps, both hit for real:

- **GitLab refuses pushes from a shallow clone** ("shallow update not
  allowed"), and `--unshallow` on fdroiddata pulls its entire history.
  Use a blobless clone instead: `git clone --filter=blob:none` gives the
  full commit graph with blobs on demand, is not shallow, and lands in
  ~190 MB. `build/fdroiddata-full` is that clone.
- In a blobless clone with both `origin` (the fork) and `upstream`
  remotes, checking out `upstream/master` makes git lazily fetch blobs
  from the `origin` promisor, which does not have them:
  `fatal: git upload-pack: not our ref …`. Verify the result with
  `git diff --name-status upstream/master HEAD` before pushing.

`fdroid checkupdates` writes `AutoName:` into the recipe when it is
absent and the CI job then fails its own `git diff --exit-code`, so that
field has to be present and correct.

**Reading the MR (!49349) without a token.** gitlab.com rejects anonymous
REST calls for MR notes/discussions (`401`), WebFetch of the MR page gets
Cloudflare's `403`, and no GitLab token lives on this machine (the fork
remote is SSH). The anonymous **GraphQL** endpoint works:

```bash
curl -s -X POST https://gitlab.com/api/graphql -H 'Content-Type: application/json' \
  -d '{"query":"{ project(fullPath:\"fdroid/fdroiddata\") { mergeRequest(iid:\"49349\") { discussions(first:50) { nodes { resolved notes(first:20) { nodes { author { username } createdAt system body position { newPath newLine } } } } } } } }"}'
```

Anonymous REST still works for the MR itself, its diff, commits and
pipelines (`/api/v4/projects/fdroid%2Ffdroiddata/merge_requests/49349[/diffs|/commits|/pipelines]`),
and for the fork's branch (`projects/sphi%2Ffdroiddata/repository/...`).

### Third-party license text (checked-in asset)

```bash
scripts/gen-third-party-licenses.sh
```

Regenerates `app/src/main/assets/licenses.json`, the data behind
Settings > About > "Licenses" (`LicensesActivity` and
`LicenseSectionActivity`). The distributed APK is GPLv3 (termux-shared's
extra-keys widget), and the permissive licenses on everything else
require their notices to ship with the binary — this asset is how both
obligations are met. See [licensing.md](licensing.md).

Regular builds never run it: the output is checked in. Re-run it after
changing a Gradle dependency, a `deps/` pin, or a compositor crate, and
commit the result. Inputs, all read from the working tree:

- `LICENSE` / `LICENSE.MIT` — the GPLv3 text and TAWC's own terms
- `deps/**/{LICENSE,COPYING}*` — vendored native and Java sources
- `cargo metadata` for `compositor/`, with per-crate texts read out of
  the local `~/.cargo` registry checkout
- `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`
  for Maven artifacts, mapped to licenses by the `GRADLE_LICENSES`
  table in the script
- `licenses/` — checked-in texts for the few artifacts whose license
  lives only in a POM or on a project website, or that are checked in
  directly (the Hack terminal font)

So it needs populated dep checkouts and a warm cargo registry. It fails
loudly rather than silently omitting a component: an unmapped Maven
coordinate or a vendored checkout with no license file is an error, so
new dependencies have to be classified before the file regenerates.

Output shape matters for the UI. Components are grouped by license
*family* so the index screen is ~14 rows rather than one endless page,
and identical texts are shared (deduplicated on a whitespace-normalized
key, so indentation differences don't scatter one Apache-2.0 into a
dozen entries). Texts are never rewritten for grouping — only the key is
normalized. Hard-wrapped prose is reflowed into single paragraphs so
Android can rewrap it to the screen; blocks that don't look like prose
stay verbatim and render monospace.

### File types of the Android Installer (checked-in generated asset)

`app/src/main/assets/android-installer/mime.cache` is made from `tawc-android-bundles.xml` beside it. After a change of the XML, with the host package `shared-mime-info`: put the XML into `<dir>/packages/`, run `update-mime-database <dir>`, copy `<dir>/mime.cache` back. What it is for: [apk-install.md](apk-install.md).

### App icon (checked-in generated assets)

**`app/icon.svg` is the source of truth.** Every other form of the mark is
generated from it by `scripts/gen-icon.sh`:

| Generated file | Where it shows up |
|----------------|-------------------|
| `app/src/main/res/drawable/ic_launcher_foreground.xml` | foreground layer of the adaptive launcher icon (`mipmap-anydpi-v26/ic_launcher.xml`): the home screen, the app switcher, TAWC's own logo, and pinned Linux-app shortcuts (`EntryShortcuts` falls back to `R.mipmap.ic_launcher`) |
| `app/src/main/res/values/icon_colors.xml` | `tawc_icon_bg`, the adaptive icon's background layer |
| `fastlane/metadata/android/en-US/images/icon.png` | the F-Droid store listing (512×512) |

`mipmap-anydpi-v26/ic_launcher.xml` is hand-written — it only wires the two
layers together and has no artwork in it.

To change the icon:

1. Edit `app/icon.svg` in Inkscape.
2. Run `scripts/gen-icon.sh`.
3. Commit the SVG and all four generated files together.

```bash
scripts/gen-icon.sh           # regenerate everything
scripts/gen-icon.sh --check   # verify the checked-in files match the SVG
scripts/gen-icon.sh --size=N  # store icon at another size
```

Nothing runs the generator automatically: the app build must not depend on
an SVG rasteriser, and the icon changes about once a year. `--check` is the
guard against the checked-in files drifting from the source; it needs no
rasteriser for the vector outputs.

Constraints on the SVG, all enforced by the script — it fails naming what
it could not translate rather than quietly dropping it from the icon:

- **Paths only.** The translation to Android's vector format is structural
  (`pathData` is SVG path syntax), so shapes, strokes and text have to
  become paths first: in Inkscape, select all, then Path > Object to Path
  (and Path > Stroke to Path for strokes). Empty text frames left behind by
  that conversion are ignored.
- **Flat fills.** No gradients or patterns.
- **Group transforms** may be translate/scale/rotate, or a matrix with no
  rotation or skew; each becomes a nested Android `<group>`.
- **The background colour is the SVG page colour** (Inkscape: Document
  Properties > Background), not a drawn rectangle — that is what
  `icon_colors.xml` is generated from.

The safe-zone scale (0.60) lives in the script. Android masks the outer
edge of an adaptive icon away, so the foreground has to sit inside the
central safe zone; the store PNG uses the same scale so it matches what
launchers actually draw.

### Store metadata (checked-in assets)

`fastlane/metadata/android/en-US/` holds the F-Droid store listing in the
standard fastlane layout — F-Droid reads it straight out of the source
repo, so it ships by being committed, not by being built:

| File                              | Limit  | Notes                                    |
|-----------------------------------|--------|------------------------------------------|
| `title.txt`                       | 50     | keep in sync with the `app_name` string  |
| `short_description.txt`           | 80     | one line, shown in listings              |
| `full_description.txt`            | 4000   | the listing body                         |
| `changelogs/<versionCode>.txt`    | 500    | one per release; `1.txt` for `v1`        |
| `images/icon.png`                 | 512×512| generated, see above                     |
| `images/phoneScreenshots/*.png`   | —      | ordered by filename                      |

Each release needs a new `changelogs/<versionCode>.txt` — that is the only
recurring F-Droid chore once the recipe is merged (see
[release.md](release.md)).

## Install and launch

```bash
scripts/app-build-install.sh
```

Picks the device from `.tawctarget` / `TAWC_TARGET` via
`scripts/lib/select-device.sh`, builds through `scripts/build-app.sh`,
installs, force-stops, and launches `MainActivity` (which starts
`CompositorService`). Flags: `--no-build` to reuse the existing APK;
`--no-launch` to install without starting (used by
`run-integration-tests.sh`).

**App IDs: dev vs production.** Debug builds are
`me.phie.tawc.dev`, labelled "TAWC (dev)" with a purple launcher icon; release
builds (the ones the user signs) are `me.phie.tawc`. A phone holding a
release-signed `me.phie.tawc` can't take a debug-signed build under the
same ID without an uninstall (which deletes its distros), so dev
iteration always uses the `.dev` ID beside it. Each ID has its own data
dir (`/data/data/<id>/`), so install a distro into the dev app first.
Only run one of the two compositors at a time.

Mechanics: the debug `applicationIdSuffix` comes from
`-PtawcAppIdSuffix` (default `.dev`; empty for the plain ID). Host
tooling reads `TAWC_PACKAGE` (default `me.phie.tawc.dev`, resolved by
`scripts/lib/tawc-package.sh`, and `app_package()` in the integration
crate): `build-app.sh`, `app-build-install.sh`, `tawc-exec.sh` /
`rootfs-run.sh`, the install-id lookup and the integration suite all
follow it. The exec broker socket is `<id>.exec`. `TAWC_PACKAGE=me.phie.tawc`
builds a debug APK under the plain ID — only for a device without a
release-signed install, and only when asked. The dev label lives in
`app/src/debug/res/values/strings.xml`; the purple launcher foreground
`app/src/debug/res/drawable/ic_launcher_foreground.xml` is generated by
`scripts/gen-icon.sh`. Only the launcher icon is purple — in-app icons and
colours match release.

Note: `am start` directly into `.compositor.CompositorActivity` does
not work — go through `MainActivity` (the script does this).

After reinstalling, the compositor restarts with a new Wayland socket.
Any running chroot clients (Firefox, etc.) will be connected to the
old socket and show black screens — kill and relaunch them.

Installing or upgrading the APK causes the next app start to re-extract
bundled runtime assets and re-run `TawcInstaller` against existing
rootfs metadata when the `tawcStamp` changes. Under tawcroot the
libhybris / gfxstream / Mesa-Zink trees are RO-bound from the extract,
so they track the APK with no per-rootfs copy; proot/chroot rootfses
get real-file copies under the same `/usr/lib/...` namespaces via the
provider/manifest mechanism. See notes/installation.md "Copy vs bind".

## Device setup

SELinux enforcing mode is supported. `ChrootMounter` applies the needed
SELinux policy rule (`type_transition magisk tmpfs file appdomain_tmpfs`)
via `magiskpolicy --live` on every chroot entry.

## Vendored xkb data

The compositor needs xkeyboard-config data for `libxkbcommon` to load keymaps, and Xwayland reads the same files (`-Dxkb_dir`). This is **not** built: it's a pure data drop, vendored in `app/src/main/assets/xkb/` and extracted to the app's data dir (`files/xkb`) by `CompositorService.onCreate` before `nativeStartCompositor`. Versioned via `files/xkb/.version`.

The data came from the chroot's `/usr/share/xkeyboard-config-2/`
(Arch Linux ARM `xkeyboard-config` package). To update:

```bash
adb shell mkdir -p /data/local/tmp/tawc-dev
adb shell "su -c 'cd /data/data/me.phie.tawc/distros/arch/rootfs/usr/share/xkeyboard-config-2 && tar cf /data/local/tmp/tawc-dev/xkb-data.tar .'"
adb pull /data/local/tmp/tawc-dev/xkb-data.tar tmp/xkb-data.tar
rm -rf app/src/main/assets/xkb
mkdir -p app/src/main/assets/xkb
tar xf tmp/xkb-data.tar -C app/src/main/assets/xkb/ --exclude='*.xml' --exclude='*.lst' --exclude='*.dtd'  # lists for settings programs
rm tmp/xkb-data.tar
adb shell "rm /data/local/tmp/tawc-dev/xkb-data.tar"
```

## Chroot package gotchas

- **Always `pacman -Syu` before installing GTK4 (or anything else recent).**
  Plain `pacman -S gtk4` installs the current gtk4 package but does **not**
  upgrade already-installed deps like `glib2`. GTK4 4.22 references
  `g_get_monotonic_time_ns`, which only exists in `glib2` >= 2.88 — if the
  chroot still has an older glib2 (e.g. 2.86.4), `gtk4-demo` will fail with
  `symbol lookup error: /usr/lib/libgtk-4.so.1: undefined symbol:
  g_get_monotonic_time_ns` on the first lazy PLT resolution. `pacman -Syu`
  (or `pacman -Sy gtk4` to at least pull a fresh package db) fixes it.

## Debug app & integration tests

See [testing.md](testing.md) for full details.

```bash
scripts/run-integration-tests.sh           # package setup, deploy, cargo test
```

## App unit tests

Host-side JUnit tests for the Kotlin app live in `app/src/test/`. The other unit tests are in [testing.md](testing.md) "Unit tests on the PC".

```bash
./gradlew :app:testDebugUnitTest                                # on the host
scripts/docker/run.sh ./gradlew :app:testDebugUnitTest          # in the build container
scripts/docker/run.sh ./gradlew :app:testDebugUnitTest --tests '*ZtPolicyTest'
```

They need no native code and build none: everything outside AGP hangs on the Gradle task `nativeParts`, which only the tasks that package `jniLibs` and assets (and lint) depend on. Hook new native tasks there, never onto `preBuild`: that made each test run rebuild native parts with the debug graphics set and left the next release build to do them again.

Deps: `junit:junit` plus the real `org.json:json` artifact, which
shadows the throw-on-use stubs in the mockable android.jar so
`JSONObject`-based code runs off-device.

`scripts/test-notifications.sh` checks the Linux notification server against real D-Bus software (see [notifications.md](notifications.md)): it runs `NotificationBusIT` in the Docker build image while a host `dbus-daemon`, `notify-send` and `gdbus` act as bus and clients. Host packages for it, beyond Docker: `dbus` (Arch) or `dbus-daemon` (Debian/Ubuntu), `libnotify` / `libnotify-bin` (0.8+), and `glib2` / `libglib2.0-bin` (`gdbus`).

`scripts/test-app-scripts.sh` tests the catalog's guest-side scripts and measures their sizes (see [app-installer.md](app-installer.md) "Testing"). Host requirements: Docker that allows `--privileged` containers (they chroot into rootfs dirs under `tmp/app-scripts/`, several GB), and for the arm64 runs the qemu-aarch64 binfmt handler, registered with `docker run --privileged --rm tonistiigi/binfmt:qemu-v10.2.3 --install arm64` (it does not survive a host reboot). Everything else runs in its own helper image.
