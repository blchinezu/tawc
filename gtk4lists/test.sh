#!/bin/bash
# Stress test of the GTK 4 module on the PC, in a Debian sid container with a
# headless Weston: cover.c scrolls, jumps, resizes and changes lists at random
# and checks after every frame that no row is missing.
#
#     gtk4lists/test.sh [FRAMES] [SEED...]
#
# Prints each run without the module (GTK by itself) and with it. Fails when
# a run with the module had a gap for more than two frames; GTK alone has such
# short ones too, after changes in a list with sections.
set -euo pipefail

cd "$(dirname "$0")"
FRAMES="${1:-1200}"
shift || true
SEEDS=("$@")
[ ${#SEEDS[@]} -gt 0 ] || SEEDS=(1 2)

docker build -q -t tawc-gtk4-test - >/dev/null <<'D'
FROM debian:sid
RUN apt-get update -qq && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
    libgtk-4-dev gcc libc6-dev pkgconf weston fonts-dejavu-core adwaita-icon-theme && useradd -m user
D
docker run --rm -i -v "$PWD:/src:ro" tawc-gtk4-test bash -s "$FRAMES" "${SEEDS[@]}" <<'T'
set -e
mkdir -p /m/4.0.0/immodules
gcc -O2 -Wall -Wextra -Wno-unused-parameter -shared -fPIC -Wl,-z,nodelete $(pkg-config --cflags gio-2.0) -o /m/4.0.0/immodules/libtawc-lists.so /src/lists.c -lm
gcc -O1 -o /cover /src/cover.c $(pkg-config --cflags --libs gtk4) -lm
frames=$1; shift
export XDG_RUNTIME_DIR=/run/user WAYLAND_DISPLAY=wl GSK_RENDERER=cairo GSETTINGS_BACKEND=memory HOME=/home/user
install -d -m 700 -o user $XDG_RUNTIME_DIR
as() { setpriv --reuid=user --regid=user --clear-groups "$@"; }
as weston --backend=headless --width=2560 --height=1600 --scale=2 --renderer=pixman --socket=wl --idle-time=0 >/tmp/weston.log 2>&1 &
sleep 1.5
for seed in "$@"; do
    for kind in list grid sections across; do
        (as timeout 300 /cover $kind $frames $seed 2>/dev/null | sed "s/^/GTK alone, seed $seed, /") &
        (GTK_PATH=/m as timeout 300 /cover $kind $frames $seed 2>/dev/null | sed "s/^/module,    seed $seed, /" | tee /tmp/m-$seed-$kind) &
    done
    # Weston stays; wait for the runs only.
    wait $(jobs -p | tail -n +2)
done
[ "$(cat /tmp/m-* | grep -c 'frames with a gap')" = $((4 * $#)) ] || { echo "FAILED: a run didn't finish"; exit 1; }
if cat /tmp/m-* | grep -vE 'longest [0-2] in a row'; then echo "FAILED: rows were missing"; exit 1; fi
echo OK
T
