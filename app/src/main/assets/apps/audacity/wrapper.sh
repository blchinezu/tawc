# The launcher TAWC puts first on PATH, sourced by both scripts and upkeep.sh.
tawc_write_file /usr/local/bin/audacity 755 <<'WRAPPER'
#!/bin/sh
# Installed by TAWC: Audacity 4+ on the GPU, but in software on Graphics "CPU".
# In software its clips are blank, without title and waveform (Qt can't draw
# their masks there); software GL shows them for five cores all the time.
d=${XDG_DATA_HOME:-$HOME/.local/share}/Audacity/Audacity4
# Where Audacity itself notes that a version of it can't use the GPU.
f=$d/required_graphicsapi.dat
if [ "$LIBGL_ALWAYS_SOFTWARE" != 1 ]; then
    # Up to 1.60.5 this wrapper wrote that note: gone, once. A later one is
    # Audacity's own and stays.
    if [ ! -e "$d/tawc-gpu" ]; then
        rm -f "$f"
        mkdir -p "$d" && : >"$d/tawc-gpu"
    fi
else
    rm -f "$d/tawc-gpu"
    v=$(dpkg-query -W -f='${Version}' audacity 2>/dev/null || pacman -Q audacity 2>/dev/null | cut -d' ' -f2)
    v=${v#*:}
    v=${v%%[-+~]*}
    case $v in
    '' | [0-3].*) ;;
    *) mkdir -p "$d" && printf '%s' "$v|software|3" >"$f" ;;
    esac
fi
exec /usr/bin/audacity "$@"
WRAPPER
