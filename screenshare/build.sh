#!/bin/bash
# Cross-compile tawc-share for the arm64 glibc distros:
#
#     screenshare/build.sh OUTPUT
#
# It links against libpipewire-0.3.so.0, which every distro with PipeWire
# has. Only the headers are needed here (libpipewire-0.3-dev); the
# library to link with is a stub made from the symbols the program uses.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="${1:?usage: screenshare/build.sh OUTPUT}"
WORK="$DIR/../build/screenshare"
CC="${CC:-aarch64-linux-gnu-gcc}"
PREFIX="${CC%gcc}"

command -v "$CC" >/dev/null || { echo "ERROR: $CC not found (notes/building.md, \"Host packages\")" >&2; exit 1; }
pkg-config --exists libpipewire-0.3 || { echo "ERROR: PipeWire headers not found (libpipewire-0.3-dev)" >&2; exit 1; }

rm -rf "$WORK"
mkdir -p "$WORK" "$(dirname "$OUT")"
# shellcheck disable=SC2046
"$CC" -O2 -Wall -Wextra -Wno-unused-parameter -Wno-missing-field-initializers -Werror \
    -ffile-prefix-map="$DIR=screenshare" \
    $(pkg-config --cflags-only-I libpipewire-0.3) -c "$DIR/tawc-share.c" -o "$WORK/tawc-share.o"
"${PREFIX}nm" -u "$WORK/tawc-share.o" | awk '$2 ~ /^pw_/ { print "void " $2 "(void) {}" }' >"$WORK/stub.c"
[ -s "$WORK/stub.c" ] || { echo "ERROR: no PipeWire symbols in tawc-share" >&2; exit 1; }
"$CC" -shared -fPIC -Wl,-soname,libpipewire-0.3.so.0 "$WORK/stub.c" -o "$WORK/libpipewire-0.3.so"
"$CC" -Wl,--build-id=none "$WORK/tawc-share.o" -L"$WORK" -lpipewire-0.3 -o "$OUT"
"${PREFIX}strip" "$OUT"
