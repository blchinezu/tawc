# The thumbnail wrapper and D-Bus service copies thumbnails.sh put in /usr/local.
if [ ! -e /usr/bin/nautilus ]; then
    rm -f /usr/local/bin/nautilus
    for f in /usr/local/share/dbus-1/services/org.gnome.Nautilus.service \
        /usr/local/share/dbus-1/services/org.freedesktop.FileManager1.service; do
        if head -n1 "$f" 2>/dev/null | grep -q '^# Installed by TAWC'; then rm -f "$f"; fi
    done
fi
