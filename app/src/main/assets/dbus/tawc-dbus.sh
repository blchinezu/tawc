#!/bin/sh
# TAWC's session bus for this distro (notes/notifications.md). Apps find
# it through DBUS_SESSION_BUS_ADDRESS=unix:path=/tmp/bus; TAWC serves
# org.freedesktop.Notifications and the appearance portal on it from the
# app side (notes/appearance.md). The login shell reads this file (`.`)
# and becomes the daemon: the first program waits for it, so nothing else
# is started on the way. TAWC has removed an old /tmp/bus.
# Exit 3: dbus-daemon isn't installed.
command -v dbus-daemon >/dev/null 2>&1 || exit 3
exec dbus-daemon --config-file=/usr/share/tawc/dbus/session.conf --nofork --nopidfile
