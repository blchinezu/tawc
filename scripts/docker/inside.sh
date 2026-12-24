#!/bin/bash
# Runs inside the tawc-build container (started by build-apk.sh or run.sh
# next to this file). On first use it installs the Android SDK/NDK, the pinned
# Rust toolchain and cargo-ndk into $HOME (the bind-mounted
# tmp/docker-home/), then hands its arguments to scripts/build-app.sh,
# with a leading --release to scripts/build-release-apk.sh, or with a
# leading --run runs them as a command.
# Every step is skipped when its result is already there.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/../.." && pwd)"
prop() { sed -n "s/^$1=//p" "$ROOT_DIR/gradle.properties"; }
NDK_VERSION="$(prop ndkVersion)"
COMPILE_SDK="$(prop compileSdkVersion)"
# AGP 8.9's default build-tools; release signing needs 35 or newer.
BUILD_TOOLS=35.0.0
CMDLINE_TOOLS_ZIP=commandlinetools-linux-13114758_latest.zip
CARGO_NDK_VERSION=4.1.2
DL="$HOME/downloads"
mkdir -p "$DL"

if [ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]; then
    echo "==> Android cmdline-tools"
    curl -fL --retry 3 -o "$DL/$CMDLINE_TOOLS_ZIP" \
        "https://dl.google.com/android/repository/$CMDLINE_TOOLS_ZIP"
    rm -rf "$DL/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
    unzip -q "$DL/$CMDLINE_TOOLS_ZIP" -d "$DL"
    mkdir -p "$ANDROID_HOME/cmdline-tools"
    mv "$DL/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
    rm -f "$DL/$CMDLINE_TOOLS_ZIP"
fi

if [ ! -d "$ANDROID_HOME/platforms/android-$COMPILE_SDK" ] \
    || [ ! -d "$ANDROID_HOME/build-tools/$BUILD_TOOLS" ] \
    || [ ! -d "$ANDROID_HOME/ndk/$NDK_VERSION" ]; then
    echo "==> Android SDK packages (accepting the SDK licenses)"
    { yes || true; } | sdkmanager --licenses >/dev/null
    sdkmanager --install "platforms;android-$COMPILE_SDK" \
        "build-tools;$BUILD_TOOLS" "ndk;$NDK_VERSION"
fi

if ! command -v rustup >/dev/null; then
    echo "==> rustup"
    base=https://static.rust-lang.org/rustup/dist/x86_64-unknown-linux-gnu
    curl -fsSL --retry 3 -o "$DL/rustup-init" "$base/rustup-init"
    want="$(curl -fsSL --retry 3 "$base/rustup-init.sha256" | cut -d' ' -f1)"
    echo "$want  $DL/rustup-init" | sha256sum -c --quiet
    chmod +x "$DL/rustup-init"
    "$DL/rustup-init" -y --no-modify-path --profile minimal --default-toolchain none
    rm -f "$DL/rustup-init"
fi
# Installs the channel and targets pinned in rust-toolchain.toml.
toolchain() { ( cd "$ROOT_DIR" && rustup toolchain install >/dev/null && rustup show active-toolchain ); }
if [ "${1:-}" = "--run" ]; then
    # Only the command's own output, unless this fails.
    said="$(toolchain 2>&1)" || { echo "$said" >&2; exit 1; }
else
    toolchain
fi

if ! cargo ndk --version 2>/dev/null | grep -qF "$CARGO_NDK_VERSION"; then
    echo "==> cargo-ndk $CARGO_NDK_VERSION"
    ( cd "$ROOT_DIR" && cargo install cargo-ndk --version "$CARGO_NDK_VERSION" --locked )
fi

cd "$ROOT_DIR"
if [ "${1:-}" = "--release" ]; then
    shift
    exec scripts/build-release-apk.sh "$@"
fi
if [ "${1:-}" = "--run" ]; then
    shift
    exec "$@"
fi
exec scripts/build-app.sh "$@"
