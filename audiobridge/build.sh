#!/bin/bash
# Cross-compile tawc-audio, a PipeWire module, for the arm64 glibc distros:
#
#     audiobridge/build.sh OUTPUT
#
# It links against libpipewire-0.3.so.0, which every distro with PipeWire
# has. Only the headers are needed here (libpipewire-0.3-dev); the
# library to link with is a stub made from the symbols the program uses.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="${1:?usage: audiobridge/build.sh OUTPUT}"
WORK="$DIR/../build/audiobridge"
CC="${CC:-aarch64-linux-gnu-gcc}"
PREFIX="${CC%gcc}"

command -v "$CC" >/dev/null || { echo "ERROR: $CC not found (notes/building.md, \"Host packages\")" >&2; exit 1; }
pkg-config --exists libpipewire-0.3 || { echo "ERROR: PipeWire headers not found (libpipewire-0.3-dev)" >&2; exit 1; }

rm -rf "$WORK"
mkdir -p "$WORK" "$(dirname "$OUT")"
# shellcheck disable=SC2046
"$CC" -O3 -Wall -Wextra -Wno-unused-parameter -Wno-missing-field-initializers -Werror \
    -ffile-prefix-map="$DIR=audiobridge" \
    -fPIC -fvisibility=hidden $(pkg-config --cflags-only-I libpipewire-0.3) -c "$DIR/tawc-audio.c" -o "$WORK/tawc-audio.o"
"${PREFIX}nm" -u "$WORK/tawc-audio.o" | awk '$2 ~ /^pw_/ { print "void " $2 "(void) {}" }' >"$WORK/stub.c"
[ -s "$WORK/stub.c" ] || { echo "ERROR: no PipeWire symbols in tawc-audio" >&2; exit 1; }
"$CC" -shared -fPIC -Wl,-soname,libpipewire-0.3.so.0 "$WORK/stub.c" -o "$WORK/libpipewire-0.3.so"
"$CC" -shared -Wl,--build-id=none -Wl,-z,defs "$WORK/tawc-audio.o" -L"$WORK" -lpipewire-0.3 -lm -o "$OUT"
"${PREFIX}strip" "$OUT"
