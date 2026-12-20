# Thumbnails. gnome-desktop runs thumbnailers inside bwrap, which can't make
# its namespaces under TAWC, and has no fallback, so every image failed. It
# skips bwrap when SNAP_NAME is set (it does so for snaps), so Files starts
# with it set: from PATH (the launcher) through this wrapper, and from D-Bus
# (org.gnome.Nautilus, org.freedesktop.FileManager1) through copies of the
# package's service files. glycin, which the thumbnailer uses, then falls back
# to running unsandboxed by itself.
tawc_write_file /usr/local/bin/nautilus 755 <<'WRAPPER'
#!/bin/sh
# Installed by TAWC: Files makes thumbnails without bwrap.
export SNAP_NAME="${SNAP_NAME:-tawc}"
exec /usr/bin/nautilus "$@"
WRAPPER
for name in org.gnome.Nautilus org.freedesktop.FileManager1; do
    src=/usr/share/dbus-1/services/$name.service
    grep -q '^Exec=/usr/bin/nautilus' "$src" 2>/dev/null || continue
    {
        echo '# Installed by TAWC: start Files through /usr/local/bin/nautilus (thumbnails).'
        sed 's|^Exec=/usr/bin/nautilus|Exec=/usr/local/bin/nautilus|' "$src"
    } | tawc_write_file "/usr/local/share/dbus-1/services/$name.service"
done
# Images that failed before are not tried again while this mark stays.
rm -rf /root/.cache/thumbnails/fail/gnome-thumbnail-factory
