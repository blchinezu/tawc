# The launcher TAWC puts first on PATH, sourced by both scripts.
tawc_write_file /usr/local/bin/easyeffects 755 <<'WRAPPER'
#!/bin/sh
# Installed by TAWC: let Qt draw Easy Effects' window in software. On the GPU its
# meters redraw all of it 120 times a second, for six times the CPU use. Software
# GL (Graphics "CPU") costs far more still.
case ":$LD_LIBRARY_PATH:" in
*:/usr/lib/mesa-zink:*) ;;
*) export QT_QUICK_BACKEND="${QT_QUICK_BACKEND-software}" ;;
esac
# It looks for plugins in its own list of folders, which lacks Debian's arm64 one.
for d in /usr/lib/*-linux-gnu/lv2; do
    [ -d "$d" ] && export LV2_PATH="${LV2_PATH:+$LV2_PATH:}$d"
done
# A lock left by a killed run can look alive (its pid reused, or a machine-id
# Qt can't compare) and would keep it from ever starting again.
if ! grep -qsaz '^/usr/bin/easyeffects$' /proc/[0-9]*/cmdline; then
    rm -f "${XDG_RUNTIME_DIR:-/tmp}/easyeffects.lock" /tmp/runtime-*/easyeffects.lock
fi
exec /usr/bin/easyeffects "$@"
WRAPPER
