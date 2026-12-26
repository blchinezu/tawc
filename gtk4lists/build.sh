#!/bin/bash
# Cross-compile libtawc-lists.so, TAWC's GTK 4 module, for the arm64 glibc
# distros (notes/gtk4-lists.md):
#
#     gtk4lists/build.sh OUTPUT
#
# Headers: only GLib's, from the build host. The libraries to link with are
# stubs; the guest's GTK provides the real ones.
set -euo pipefail

DIR="$(cd "$(dirname "$0")" && pwd)"
OUT="${1:?usage: gtk4lists/build.sh OUTPUT}"
WORK="$DIR/../build/gtk4lists"
CC="${CC:-aarch64-linux-gnu-gcc}"
PREFIX="${CC%gcc}"

command -v "$CC" >/dev/null || { echo "ERROR: $CC not found (notes/building.md, \"Host packages\")" >&2; exit 1; }
pkg-config --exists gio-2.0 || { echo "ERROR: GLib headers not found (libglib2.0-dev, comes with libgtk-3-dev)" >&2; exit 1; }

rm -rf "$WORK"
mkdir -p "$WORK" "$(dirname "$OUT")"
# The host's own multiarch include dir would shadow the cross libc.
# shellcheck disable=SC2046
"$CC" -O2 -fPIC -std=gnu11 -Wall -Wextra -Wno-unused-parameter -Werror -ffile-prefix-map="$DIR=gtk4lists" \
    $(pkg-config --cflags-only-I gio-2.0 | tr ' ' '\n' | grep -v '^-I/usr/include/[^/]*-linux-gnu$') \
    -c "$DIR/lists.c" -o "$WORK/lists.o"

"${PREFIX}nm" -u "$WORK/lists.o" | awk '$1 == "U" { print $2 }' | sort -u >"$WORK/undefined.txt"
stub() { # LIB SONAME REGEX [EXCLUDE_REGEX]
    awk -v re="$3" -v ex="${4:-^$}" '$0 ~ re && $0 !~ ex { print "void " $0 "(void) {}" }' "$WORK/undefined.txt" >"$WORK/$1.c"
    "$CC" -shared -fPIC -Wl,-soname,"$2" "$WORK/$1.c" -o "$WORK/lib$1.so"
}
GOBJECT='^g_(type|object|signal)_'
stub gtk-4 libgtk-4.so.1 '^gtk_'
stub gobject-2.0 libgobject-2.0.so.0 "$GOBJECT"
stub glib-2.0 libglib-2.0.so.0 '^g_' "$GOBJECT"

# -z nodelete: GLib unloads the module after looking at it, but it has put
# its functions into GTK's classes.
"$CC" -shared -Wl,-z,nodelete -Wl,-z,defs -Wl,--as-needed -Wl,--build-id=none \
    "$WORK/lists.o" -L"$WORK" -lgtk-4 -lgobject-2.0 -lglib-2.0 -lm -o "$OUT"
"${PREFIX}strip" "$OUT"
