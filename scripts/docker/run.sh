#!/bin/bash
# Run a command in the build container, from the repo root:
#
#   scripts/docker/run.sh ./gradlew :app:testDebugUnitTest --tests '*ZtPolicyTest'
#   scripts/docker/run.sh scripts/test-compositor-units.sh
#   scripts/docker/run.sh tawcroot/test.sh --host
#
# Same image, toolchains and caches as build-apk.sh next to this file.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
ROOT_DIR="$(cd "$SCRIPT_DIR/../.." && pwd)"
IMAGE="${TAWC_DOCKER_IMAGE:-tawc-build}"
HOME_DIR="$ROOT_DIR/tmp/docker-home"
[ "$#" -gt 0 ] || { sed -n '2,/^set -/p' "$0" | sed 's/^# \?//;$d'; exit 2; }

docker build -q -t "$IMAGE" \
    --build-arg UID="$(id -u)" --build-arg GID="$(id -g)" \
    -f "$SCRIPT_DIR/Dockerfile" "$SCRIPT_DIR" >/dev/null

mkdir -p "$HOME_DIR"
tty=()
if [ -t 0 ] && [ -t 1 ]; then tty=(-t); fi
# nofile: tawcroot's fd tests need more than Docker's soft limit of 1024.
exec docker run --rm --init -i "${tty[@]}" \
    --ulimit nofile=65536:524288 \
    -v "$ROOT_DIR:$ROOT_DIR" \
    -v "$HOME_DIR:/home/builder" \
    -w "$ROOT_DIR" \
    "$IMAGE" "$SCRIPT_DIR/inside.sh" --run "$@"
