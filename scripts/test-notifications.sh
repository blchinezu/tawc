#!/bin/bash
# Checks TAWC's notification server (app/.../notify/) against real D-Bus
# software: a host dbus-daemon running TAWC's bus config, libnotify's
# notify-send and gdbus as clients, and the server itself in the Docker
# build container (NotificationBusIT). See notes/notifications.md.
#
# Needs on the host: docker, dbus-daemon, notify-send (libnotify 0.8+),
# gdbus. Output and scratch files go to tmp/notif-it/.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "$0")/.." && pwd)"
DIR="$ROOT_DIR/tmp/notif-it"
IMAGE="${TAWC_DOCKER_IMAGE:-tawc-build}"
die() { echo "test-notifications: $*" >&2; exit 1; }
for tool in docker dbus-daemon notify-send gdbus; do
    command -v "$tool" >/dev/null || die "$tool is missing"
done

rm -rf "$DIR"
mkdir -p "$DIR"
# The host's AppArmor mediation would refuse the Docker-confined server.
sed -e "s#unix:path=/tmp/bus#unix:path=$DIR/bus#" -e 's#</busconfig>#  <apparmor mode="disabled"/>\n</busconfig>#' \
    "$ROOT_DIR/app/src/main/assets/dbus/session.conf" >"$DIR/session.conf"
dbus-daemon --config-file="$DIR/session.conf" --nofork --nopidfile >"$DIR/dbus.log" 2>&1 &
bus_pid=$!
docker_pid=
container="tawc-notif-it-$$"
cleanup() {
    kill "$bus_pid" 2>/dev/null || true
    [ -n "$docker_pid" ] && docker rm -f "$container" >/dev/null 2>&1 || true
}
trap cleanup EXIT

docker run --rm -i --name "$container" \
    -v "$ROOT_DIR:$ROOT_DIR" -v "$ROOT_DIR/tmp/docker-home:/home/builder" -w "$ROOT_DIR" \
    -e TAWC_DBUS_TEST_SOCKET="$DIR/bus" -e TAWC_DBUS_TEST_DONE="$DIR/done" -e TAWC_DBUS_TEST_UID="$(id -u)" \
    "$IMAGE" bash -c './gradlew -q -PtawcAbis=arm64-v8a -PtawcGraphics=libhybris,cpu :app:testDebugUnitTest --tests me.phie.tawc.notify.NotificationBusIT' \
    >"$DIR/gradle.log" 2>&1 &
docker_pid=$!

echo "waiting for the server (Gradle in Docker)..."
for _ in $(seq 1800); do
    [ -f "$DIR/ready" ] && break
    kill -0 "$docker_pid" 2>/dev/null || die "Gradle exited early, see $DIR/gradle.log"
    sleep 0.5
done
[ -f "$DIR/ready" ] || die "the server never came up"

export DBUS_SESSION_BUS_ADDRESS="unix:path=$DIR/bus"
call() {
    gdbus call --session --dest org.freedesktop.Notifications \
        --object-path /org/freedesktop/Notifications --method "org.freedesktop.Notifications.$1" "${@:2}"
}
fail=0
check() {
    if [ "$2" = "$3" ]; then echo "ok   $1"; else echo "FAIL $1: got '$2', want '$3'"; fail=1; fi
}

check "capabilities" "$(call GetCapabilities | grep -o "'actions'")" "'actions'"
check "server info" "$(call GetServerInformation | grep -o "'TAWC'" | head -1)" "'TAWC'"
check "introspection parses" "$(gdbus introspect --session --dest org.freedesktop.Notifications \
    --object-path /org/freedesktop/Notifications | grep -c 'Notify(')" "1"
notify-send -a TestApp hello world
check "tap" "$(timeout 20 notify-send --wait --action=default=Open click-me body || true)" "default"
check "button" "$(timeout 20 notify-send --wait --action=yes=Yes --action=no=No button-me body || true)" "yes"
id="$(notify-send -p r1)"
notify-send -r "$id" r2
call CloseNotification "$id" >/dev/null
call Notify gd 0 "" image b "[]" "{'desktop-entry': <'app.desktop'>, 'urgency': <byte 2>, \
'image-data': <(2, 1, 8, true, 8, 4, [byte 0x10, 0x20, 0x30, 0xff, 0x40, 0x50, 0x60, 0x80])>}" "int32 -1" >/dev/null
notify-send -i /some/icon.png icon body
touch "$DIR/done"

wait "$docker_pid" || { echo "FAIL server-side checks, see $DIR/gradle.log"; fail=1; }
docker_pid=
check "server-side checks" "$([ -f "$DIR/jvm-ok" ] && echo yes || echo no)" "yes"
exit "$fail"
