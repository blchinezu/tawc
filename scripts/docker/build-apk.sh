#!/bin/bash
# Build a TAWC APK inside a Docker container, so the Android SDK/NDK,
# the Rust toolchain and the build caches stay off the host system.
#
# Usage:
#   scripts/docker/build-apk.sh [scripts/build-app.sh args...]
#       Debug APK (me.phie.tawc.dev). Without args:
#       --abi=arm64-v8a --no-mesa (phone ABI, release graphics set).
#   scripts/docker/build-apk.sh --release --version X.Y.Z --name some-feature
#           [scripts/build-release-apk.sh args...]
#       Release APK (me.phie.tawc) signed with a locally held key:
#       $KEYSTORE_PATH (default signing/tawc-release.jks), password from
#       $KEYSTORE_PASS or the file next to it (signing/tawc-release.pass).
#       Create the key once with scripts/docker/new-release-key.sh.
#       Every release takes a new version, above all of those listed in
#       signing/releases.txt; the app's versionName becomes
#       X.Y.Z-some-feature-v<upstream>, and the APK is copied to the
#       repo root as tawc-vX.Y.Z-some-feature-v<upstream>.apk.
#
# The image (tawc-build, ~1.6 GB in Docker's storage) holds only Debian
# packages. Toolchains and caches (~5 GB) go to tmp/docker-home/, the
# container's $HOME; build outputs land in the repo as usual. To reclaim
# the space: rm -rf tmp/docker-home && docker rmi tawc-build.
# See notes/building.md "Docker build".
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
IMAGE="${TAWC_DOCKER_IMAGE:-tawc-build}"
HOME_DIR="$ROOT_DIR/tmp/docker-home"

die() { echo "ERROR: $*" >&2; exit 1; }

env_args=(-e TAWC_PACKAGE)
release=0
if [ "${1:-}" = "--release" ]; then
    release=1
    shift
    version="" name="" rest=()
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --version) version="${2:-}"; shift; shift || true ;;
            --version=*) version="${1#--version=}"; shift ;;
            --name) name="${2:-}"; shift; shift || true ;;
            --name=*) name="${1#--name=}"; shift ;;
            *) rest+=("$1"); shift ;;
        esac
    done
    [[ "$version" =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] \
        || die "--release needs --version X.Y.Z"
    [[ "$name" =~ ^[a-z0-9]+(-[a-z0-9]+)*$ ]] \
        || die "--release needs --name: lowercase words joined by '-'"
    releases="$ROOT_DIR/signing/releases.txt"
    if [ -s "$releases" ]; then
        last="$(cut -d' ' -f1 "$releases" | sort -V | tail -1)"
        top="$(printf '%s\n%s\n' "$last" "$version" | sort -V | tail -1)"
        [ "$top" = "$version" ] && [ "$version" != "$last" ] \
            || die "version $version is not above the last release, $last ($releases)"
    fi
    upstream="$(sed -n 's/^ *versionName *= *"\([^"]*\)".*/\1/p' "$ROOT_DIR/app/build.gradle.kts" | head -1)"
    [ -n "$upstream" ] || die "no versionName in app/build.gradle.kts"
    apk_name="tawc-v$version-$name-v$upstream.apk"
    [ ! -e "$ROOT_DIR/$apk_name" ] || die "$apk_name already exists"
    export TAWC_LOCAL_VERSION="$version-$name"
    set -- --release ${rest[@]+"${rest[@]}"}

    export KEYSTORE_PATH="${KEYSTORE_PATH:-$ROOT_DIR/signing/tawc-release.jks}"
    [ -f "$KEYSTORE_PATH" ] || {
        echo "ERROR: no keystore at $KEYSTORE_PATH" >&2
        echo "       create one with scripts/docker/new-release-key.sh" >&2
        exit 1
    }
    case "$KEYSTORE_PATH" in
        "$ROOT_DIR"/*) ;;
        *) echo "ERROR: KEYSTORE_PATH must be inside $ROOT_DIR (the only host dir the container sees)" >&2; exit 1 ;;
    esac
    pass_file="${KEYSTORE_PATH%.jks}.pass"
    if [ -z "${KEYSTORE_PASS+x}" ] && [ -f "$pass_file" ]; then
        KEYSTORE_PASS="$(cat "$pass_file")"
        export KEYSTORE_PASS
    fi
    # This fork's releases have Zink since 1.29.0; upstream's don't.
    export TAWC_RELEASE_GRAPHICS="${TAWC_RELEASE_GRAPHICS:-libhybris,libhybris-zink,cpu}"
    env_args+=(-e KEYSTORE_PATH -e KEYSTORE_PASS -e KEY_PASS -e KEY_ALIAS -e TAWC_RELEASE_GRAPHICS -e TAWC_LOCAL_VERSION)
else
    [ "$#" -gt 0 ] || set -- --abi=arm64-v8a --no-mesa
fi

docker build -t "$IMAGE" \
    --build-arg UID="$(id -u)" --build-arg GID="$(id -g)" \
    -f "$SCRIPT_DIR/Dockerfile" "$SCRIPT_DIR"

mkdir -p "$HOME_DIR"
tty=()
if [ -t 0 ] && [ -t 1 ]; then tty=(-t); fi
# The repo is mounted at its host path so absolute paths baked into
# Gradle/cargo state stay valid for host builds too.
docker run --rm --init -i "${tty[@]}" \
    -v "$ROOT_DIR:$ROOT_DIR" \
    -v "$HOME_DIR:/home/builder" \
    -w "$ROOT_DIR" \
    "${env_args[@]}" \
    "$IMAGE" "$SCRIPT_DIR/inside.sh" "$@"

if [ "$release" = 1 ]; then
    # build-release-apk.sh names its output after the APK's versionName.
    built="$ROOT_DIR/app/build/outputs/apk/release/$apk_name"
    [ -f "$built" ] || die "expected $built (an APK from before this version, e.g. with --no-build?)"
    cp "$built" "$ROOT_DIR/$apk_name"
    echo "$version $name $(date +%F)" >>"$releases"
    echo "Release: $ROOT_DIR/$apk_name"
fi
