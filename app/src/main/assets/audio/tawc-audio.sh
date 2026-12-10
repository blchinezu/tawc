#!/bin/sh
# TAWC audio stack (notes/audio.md). The TAWC app copies this file to
# /usr/share/tawc/audio/ and runs it while a Linux app or terminal is
# open; edits here are overwritten. It runs PipeWire with the Android
# bridge config next to this file, plus WirePlumber and pipewire-pulse,
# and stops them all on SIGTERM or as soon as one of them exits.
exec 2>&1
dir=/usr/share/tawc/audio

missing=
for bin in pipewire wireplumber pipewire-pulse; do
    command -v "$bin" >/dev/null 2>&1 || missing="$missing $bin"
done
if [ -n "$missing" ]; then
    echo "not installed:$missing"
    exit 3
fi

# PipeWire and WirePlumber read drop-ins from $XDG_CONFIG_HOME on top
# of the distro defaults; point only these daemons at TAWC's.
export XDG_CONFIG_HOME="$dir/config"
runtime="${XDG_RUNTIME_DIR:-/tmp}"

pids=
stop() {
    trap - TERM INT HUP
    [ -n "$pids" ] && kill $pids 2>/dev/null
    wait
    exit 0
}
trap stop TERM INT HUP

# A socket left by a stack that was killed outright would pass the
# readiness check below before the new daemon binds.
rm -f "$runtime/pipewire-0" "$runtime/pipewire-0-manager"
pipewire &
pids=$!
i=0
while [ ! -S "$runtime/pipewire-0" ] && [ "$i" -lt 100 ]; do
    sleep 0.1
    i=$((i + 1))
done
wireplumber &
pids="$pids $!"
pipewire-pulse &
pids="$pids $!"
echo "started"

while kill -0 $pids 2>/dev/null; do
    sleep 5 &
    wait $!
done
echo "a daemon exited, stopping"
stop
