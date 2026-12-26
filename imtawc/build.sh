#!/bin/bash
# Cross-compile im-tawc.so, TAWC's GTK 3 module, for the arm64 glibc
# distros: the input method for X11 programs (notes/text-input.md "X11
# programs") and the fix for popovers ("Popovers" there):
#
#     imtawc/build.sh OUTPUT
#
# Headers come from the build host's GTK 3 and Wayland (libgtk-3-dev,
# libwayland-dev, wayland-scanner): GLib, GTK and libwayland lay out
# their structs the same on every 64-bit little-endian Linux. The
# libraries to link with are stubs made from the symbols the module uses;
# the guest's GTK provides the real ones.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="${1:?usage: imtawc/build.sh OUTPUT}"
WORK="$DIR/../build/imtawc"
PROTOCOLS="$DIR/../compositor/protocols"
CC="${CC:-aarch64-linux-gnu-gcc}"
PREFIX="${CC%gcc}"

command -v "$CC" >/dev/null || { echo "ERROR: $CC not found (notes/building.md, \"Host packages\")" >&2; exit 1; }
command -v wayland-scanner >/dev/null || { echo "ERROR: wayland-scanner not found (libwayland-bin)" >&2; exit 1; }
pkg-config --exists gtk+-3.0 wayland-client || { echo "ERROR: GTK 3 or Wayland headers not found (libgtk-3-dev, libwayland-dev)" >&2; exit 1; }

rm -rf "$WORK"
mkdir -p "$WORK" "$(dirname "$OUT")"
for p in text-input-unstable-v3 tawc_x11_text_input_v1; do
    wayland-scanner client-header "$PROTOCOLS/$p.xml" "$WORK/$p-client-protocol.h"
    wayland-scanner private-code "$PROTOCOLS/$p.xml" "$WORK/$p-protocol.c"
done

# The host's own multiarch include dir would shadow the cross libc.
# shellcheck disable=SC2046
CFLAGS=(-O2 -fPIC -std=gnu11 -Wall -Wextra -Wno-unused-parameter -Wno-missing-field-initializers -Werror
    -ffile-prefix-map="$DIR=imtawc" -ffile-prefix-map="$WORK=imtawc"
    $(pkg-config --cflags-only-I gtk+-3.0 wayland-client | tr ' ' '\n' | grep -v '^-I/usr/include/[^/]*-linux-gnu$') -I"$WORK")
for f in im-tawc popovers; do
    "$CC" "${CFLAGS[@]}" -c "$DIR/$f.c" -o "$WORK/$f.o"
done
for p in text-input-unstable-v3 tawc_x11_text_input_v1; do
    "$CC" "${CFLAGS[@]}" -c "$WORK/$p-protocol.c" -o "$WORK/$p-protocol.o"
done

# One stub per library, by symbol prefix. Wayland's *_interface symbols
# are data.
"${PREFIX}nm" -u "$WORK"/*.o | awk '$1 == "U" { print $2 }' | sort -u >"$WORK/undefined.txt"
stub() { # LIB SONAME REGEX [EXCLUDE_REGEX]
    awk -v re="$3" -v ex="${4:-^$}" '$0 ~ re && $0 !~ ex {
        if ($0 ~ /_interface$/) print "char " $0 "[1];"; else print "void " $0 "(void) {}"
    }' "$WORK/undefined.txt" >"$WORK/$1.c"
    "$CC" -shared -fPIC -Wl,-soname,"$2" "$WORK/$1.c" -o "$WORK/lib$1.so"
}
GOBJECT='^g_(type|object|signal|param|value|closure|cclosure)_'
stub wayland-client libwayland-client.so.0 '^wl_'
stub gtk-3 libgtk-3.so.0 '^gtk_'
stub gdk-3 libgdk-3.so.0 '^gdk_'
stub pango-1.0 libpango-1.0.so.0 '^pango_'
stub gobject-2.0 libgobject-2.0.so.0 "$GOBJECT"
stub glib-2.0 libglib-2.0.so.0 '^g_' "$GOBJECT"

# -z nodelete: GTK unloads unused modules, but this one leaves a hook in
# GtkIMContextSimple's class and a Wayland connection behind.
"$CC" -shared -Wl,-z,nodelete -Wl,-z,defs -Wl,--as-needed -Wl,--build-id=none \
    "$WORK"/*.o -L"$WORK" -lgtk-3 -lgdk-3 -lpango-1.0 -lgobject-2.0 -lglib-2.0 -lwayland-client \
    -o "$OUT"
"${PREFIX}strip" "$OUT"
