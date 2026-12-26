Tess's Android Wayland Compositor (TAWC) is an Android app plus rootfs/build scripts for running desktop Linux programs on Android. This repo is a fork (blchinezu/tawc) of wmww/tawc.

## Quick Reference
- Build APK: `scripts/build-app.sh`; without host toolchains `scripts/docker/build-apk.sh`
- Build/install/launch: `scripts/app-build-install.sh` (`--no-build`, `--no-launch` supported)
- Launch an installed package: `adb shell am start -n <pkg>/me.phie.tawc.MainActivity`. Never launch with `adb shell monkey`: it injects a rotation event that turns the phone's auto-rotate on.
- App IDs: debug/dev builds use `me.phie.tawc.dev` ("TAWC (dev)", purple icon), the default for every build/test script; signed release builds are `me.phie.tawc`. Don't override with `TAWC_PACKAGE=me.phie.tawc` unless asked. See [notes/building.md](notes/building.md) ("App IDs").
- Compositor Rust check: use the Android build path (`scripts/build-app.sh` or Gradle app tasks). Do **not** run host `cargo check --manifest-path compositor/Cargo.toml`; `ndk-sys` only compiles for Android.
- Run in rootfs: `scripts/rootfs-run.sh '<command>'` (e.g. `'firefox --no-remote'`, `'lxterminal'`), or interactive with no command
- Integration tests: `scripts/run-integration-tests.sh [filter]` (builds/installs test deps as needed; `--no-build` reuses existing deploy)
- tawcroot tests: `tawcroot/test.sh [--host|--device] [--no-build] [FILTER...]`
- App unit tests: `./gradlew :app:testDebugUnitTest`; compositor unit tests: `scripts/test-compositor-units.sh`. Without host toolchains put `scripts/docker/run.sh` in front (runs any command in the build container)
- Logs: `adb logcat -s tawc-native` for Rust, `adb logcat -s tawc` for Kotlin
- Screenshot: use `/data/local/tmp/tawc-dev/`; analyze screenshots with a sub-agent, then delete device and host copies.

## Current Project Shape
- Install methods: `tawcroot` is default and the only release-supported method. `proot` and `chroot` are debug-only dev-loop options.
- Supported distros are **Arch Linux ARM**, **Debian sid** and **Ubuntu 24.04** (Arch x86_64 stands in for ALARM on the emulator). Manjaro ARM and Void are dev-only: see [notes/distro-options.md](notes/distro-options.md).
- The debug exec broker is the normal host-to-app command path: `scripts/tawc-exec.sh`, [notes/exec-broker.md](notes/exec-broker.md).
- SHM buffers are intentionally tinted magenta by default to expose fallback paths. Do not remove this unless explicitly asked.

## Operating Rules
- Keep docs compact here. Put durable design/build details in `notes/`; start with [notes/README.md](notes/README.md).
- This is an agent-written project. Existing code and notes may be wrong; verify against source/scripts before trusting old prose.
- When `.tawctarget` names a usable device target, verify implemented app/device-facing changes on that target before calling them done.
- If you add or change a build dependency, host package, vendored repo, env var, or toolchain version, update [notes/building.md](notes/building.md) in the same change.
- Use existing scripts instead of one-off adb/chroot commands when possible; if they are broken, fix them (or at least open an issue).
- Only commit, amend, tag, or push when explicitly asked. Git push may hang without user approval.
- NEVER write anything to GitHub without explicit instructions. Do not open or comment on GitHub issues or PRs.
- Do not run formatting tools (`cargo fmt`, `rustfmt`, etc.) unless explicitly asked.
- Do not edit `app/icon.svg` unless explicitly asked: it is the hand-drawn source of the app icon. After an asked-for change run `scripts/gen-icon.sh` and commit the SVG plus all four generated files together ([notes/building.md](notes/building.md), "App icon").
- Keep prose, comments, errors, and commit messages short unless extra detail is genuinely useful.
- Keep production logging sparse. Do not log per-frame work, per-input events, test-only milestones, or high-volume protocol chatter; prefer explicit query/debug surfaces for tests.

## Releases
- This fork publishes signed APKs as GitHub releases on blchinezu/tawc, tagged `vX.Y.Z`, only when asked. Build: `scripts/docker/build-apk.sh --release --version X.Y.Z --name some-feature`, with a version above the last one in `signing/releases.txt`; see [notes/building.md](notes/building.md) ("Docker build").
- Whatever is new since the last published release must reach existing installs by itself, at the first start after the update.
- [notes/release.md](notes/release.md) and [notes/reproducible-builds.md](notes/reproducible-builds.md) describe upstream's process (plain counter `vN`, F-Droid's buildserver VM), which this fork doesn't use.

## Issues And Plans
- Issues live in `issues/`. Do not solve them unless asked or the fix falls out of current work. Create/update them for nontrivial problems discovered during other work.
- Delete confirmed-solved issues; move still-useful context into notes first, then fix what still names the file (`scripts/check-doc-links.py` lists it).
- `issues/dev/` is for problems of tests, of features disabled in production builds, and of the development workflow.
- Future plans live in `plans/`. Do not write or execute them unless asked. When complete, move their contents into the notes and delete them.

## Device management
- Do not reboot phone/emulator without explicit permission.
- When permission is given to manage the emulator, always use `scripts/emulator.sh start|stop [rooted|rootless]`; never launch qemu/emulator directly.
- The standing device target is `./.tawctarget` (`physical`, `emulator`, or `none`). Never edit it, or override it without permission (other agents may be using other devices). With permission, use `TAWC_TARGET=physical|emulator` or `ANDROID_SERIAL=<serial>`.
- Missing/`none` target means no device interaction. If a requested task needs a device, ask which target to use.
- If `su` is available on a phone, prefer it over `adb root`.

## On-Device Files
- Rootfs installs live under `/data/data/<app-id>/distros/<id>/rootfs/`.
- Test/debug scratch outside app-private data may only use `/data/local/tmp/tawc-dev/`, exposed by `scripts/lib/tawc-scratch.sh` and the Rust integration crate. Delete screenshots/debug artifacts when done.
- Production code must not write `/data/local/...` or `/sdcard/...`; app-owned runtime state lives under `/data/data/<app-id>/` so uninstall removes it.
- Do not clone external repos into `$HOME`. Use `deps/` for vendored/tooling checkouts, and delete temporary checkouts before finishing.

## Vendored Deps
- `deps/deps.list` pins every vendored git dep; any build fails when a checkout's HEAD differs from its pin. Updating a dep means bumping its commit there in the same change. Before working on deps read [notes/building.md](notes/building.md) ("Vendored repos").
- `scripts/update-deps.sh [name...]` makes checkouts follow the pins. When a pin moved it also deletes untracked files in that checkout.
- smithay is the fork blchinezu/tawc-smithay, branch `tawc-patches`: plain commits, no tags.

## Libhybris Fork
- blchinezu/tawc-libhybris (a copy of wmww/libhybris), checkout `deps/libhybris`, docs in `deps/libhybris/TAWC_FORK.md`. Build: `scripts/build-libhybris.sh [--clean]`.
- Only commit there when asked. History after upstream is a clean patch stack, not chronological: combine logical changes; old commits may be edited.
- The final commit is always the `TAWC_FORK.md` commit; changes to that file are amended into it.
- After rewriting the fork, bump its pin in `deps/deps.list` in the same change and tag it `tawc-<DD-Mon-YYYY>-<n>`.

## Cache Proxy
- Optional dev mirror cache for debug builds, see [notes/cache-proxy.md](notes/cache-proxy.md). Never start it yourself and never wipe `build/cache-proxy/cache/`. Only when `127.0.0.1:8080` answers, pass `--arg mirrorProxy=http://127.0.0.1:8080/proxy/` to install actions and install tests.
