#!/bin/sh
# TAWC's session bus for this distro (notes/notifications.md). Apps find
# it through DBUS_SESSION_BUS_ADDRESS=unix:path=/tmp/bus; TAWC serves
# org.freedesktop.Notifications and the appearance portal on it from the
# app side (notes/appearance.md).
# Exit 3: dbus-daemon isn't installed.
command -v dbus-daemon >/dev/null 2>&1 || exit 3
rm -f /tmp/bus
exec dbus-daemon --config-file=/usr/share/tawc/dbus/session.conf --nofork --nopidfile
