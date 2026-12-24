#!/bin/sh
# TAWC audio stack (notes/audio.md). The TAWC app copies this file to
# /usr/share/tawc/audio/ and runs it while a Linux app or terminal is
# open; edits here are overwritten. It runs PipeWire, WirePlumber and
# pipewire-pulse with the config next to this file, and stops them all on
# SIGTERM or as soon as one of them exits. The two Android devices come
# from the tawc-audio module in PipeWire, or, with "fifo", from
# PipeWire's own pipe-tunnel module.
#
# Exit codes: 3 not installed, 4 the tawc-audio module doesn't work here,
# 5 the app is gone, 1 a daemon exited.
exec 2>&1
dir=/usr/share/tawc/audio
route=${1:-client}

missing=
for bin in pipewire wireplumber pipewire-pulse; do
    command -v "$bin" >/dev/null 2>&1 || missing="$missing $bin"
done
if [ -n "$missing" ]; then
    echo "not installed:$missing"
    exit 3
fi

# Sound can't wait for its turn on a busy device. Everything started
# below inherits it.
renice -n -11 -p $$ >/dev/null 2>&1

# PipeWire and WirePlumber read drop-ins from $XDG_CONFIG_HOME on top
# of the distro defaults; point only these daemons at TAWC's.
export XDG_CONFIG_HOME="$dir/config"
[ "$route" = fifo ] && XDG_CONFIG_HOME="$dir/config-fifo"
runtime="${XDG_RUNTIME_DIR:-/tmp}"

daemons=
stop() {
    trap '' TERM INT HUP
    trap - CHLD
    [ -n "$daemons" ] && kill $daemons 2>/dev/null
    wait
    exit "$1"
}
trap 'stop 0' TERM INT HUP

# A program that talks ALSA picks its own buffer, and PortAudio's low latency
# (Audacity with input monitoring on) picks one shorter than a cycle of our
# graph: it runs empty in every cycle. At least 16 KiB, which is two cycles of
# 1024 frames in stereo and 32 bit. Another drop-in with a later name wins.
# client-rt.conf is what the ALSA plugin of older PipeWires (1.0) reads.
alsa='# Written by TAWC (tawc-audio.sh), edits are overwritten.
alsa.properties = {
    alsa.buffer-bytes = { min = 16384 }
}'
for name in client client-rt; do
    [ -e "/usr/share/pipewire/$name.conf" ] || continue
    conf="/etc/pipewire/$name.conf.d/50-tawc.conf"
    [ "$(cat "$conf" 2>/dev/null)" = "$alsa" ] ||
        (umask 022 && mkdir -p "${conf%/*}" && printf '%s\n' "$alsa" >"$conf")
done

# next_exit sleeps until a child ends: bash can wait for any one of them,
# elsewhere (dash) a trapped CHLD interrupts "wait".
if [ -n "$BASH_VERSION" ]; then
    next_exit() { wait -n; }
else
    trap : CHLD
    next_exit() { wait; }
fi

# A socket left by a stack that was killed outright would pass the
# readiness check below before the new daemon binds.
rm -f "$runtime/pipewire-0" "$runtime/pipewire-0-manager" "$dir/status"
if [ "$route" = fifo ]; then
    pipewire &
else
    # Our module's directory next to PipeWire's own.
    modules=
    for d in /usr/lib/*/pipewire-0.3 /usr/lib/pipewire-0.3 /usr/lib64/pipewire-0.3; do
        [ -d "$d" ] && modules="$modules:$d"
    done
    PIPEWIRE_MODULE_DIR="$dir/module$modules" pipewire &
fi
pipewire=$!
daemons=$pipewire
i=0
while [ ! -S "$runtime/pipewire-0" ] && [ "$i" -lt 100 ] && kill -0 "$pipewire" 2>/dev/null; do
    sleep 0.1
    i=$((i + 1))
done
wireplumber &
daemons="$daemons $!"
pipewire-pulse &
daemons="$daemons $!"
echo "started ($route)"

while :; do
    for pid in $daemons; do
        kill -0 "$pid" 2>/dev/null && continue
        echo "a daemon exited, stopping"
        [ "$route" = fifo ] && stop 1
        # The module ends PipeWire if it has to, and says why. No word
        # from it: the devices were never there.
        code=$(cat "$dir/status" 2>/dev/null)
        stop "${code:-4}"
    done
    next_exit
done
