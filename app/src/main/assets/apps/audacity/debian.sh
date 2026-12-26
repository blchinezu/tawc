# Audacity (Audacity 4 is Qt 6: add the GTK platform theme, which TAWC uses for
# light/dark through QT_QPA_PLATFORMTHEME=gtk3).
packages=(audacity qt6-gtk-platformtheme)
tawc_install "${packages[@]}"
# Audacity 4 draws in software: the GPU gains it nothing, and on Graphics "CPU"
# it would be far slower (TAWC's notes/app-installer.md). This wrapper, which
# comes first on PATH, writes Audacity's own graphics fallback file for the
# installed version, since a new version ignores an older file.
tawc_write_file /usr/local/bin/audacity 755 <<'WRAPPER'
#!/bin/sh
# Installed by TAWC: make Audacity 4+ render Qt Quick in software.
v=$(dpkg-query -W -f='${Version}' audacity 2>/dev/null || pacman -Q audacity 2>/dev/null | cut -d' ' -f2)
v=${v#*:}
v=${v%%[-+~]*}
case $v in
'' | [0-3].*) ;;
*)
    d=${XDG_DATA_HOME:-$HOME/.local/share}/Audacity/Audacity4
    want="$v|software|3"
    if [ "$(cat "$d/required_graphicsapi.dat" 2>/dev/null)" != "$want" ]; then
        mkdir -p "$d" && printf '%s' "$want" >"$d/required_graphicsapi.dat"
    fi
    ;;
esac
exec /usr/bin/audacity "$@"
WRAPPER
