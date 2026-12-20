#!/bin/bash
# Cross-compile libtawc-vkredirect.so (glibc LD_AUDIT library) for the arm64
# glibc distros:
#
#     vkredirect/build.sh OUTPUT
#
# It needs only libc. See notes/gpu-programs.md.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="${1:?usage: vkredirect/build.sh OUTPUT}"
CC="${CC:-aarch64-linux-gnu-gcc}"
PREFIX="${CC%gcc}"

command -v "$CC" >/dev/null || { echo "ERROR: $CC not found (notes/building.md, \"Host packages\")" >&2; exit 1; }

mkdir -p "$(dirname "$OUT")"
"$CC" -O2 -Wall -Wextra -Werror -shared -fPIC -Wl,--build-id=none \
    -ffile-prefix-map="$DIR=vkredirect" "$DIR/tawc-vkredirect.c" -o "$OUT"
"${PREFIX}strip" "$OUT"
