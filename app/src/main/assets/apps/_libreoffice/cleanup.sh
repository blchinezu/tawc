# After an uninstall: forget LibreOffice parts whose launcher is gone, and drop
# hidden copies of launchers that are gone.
. ./parts.sh
for m in "$TAWC_LO_PARTS"/*; do
    [ -f "$m" ] || continue
    [ -e "/usr/share/applications/libreoffice-${m##*/}.desktop" ] || rm -f "$m"
done
tawc_lo_refresh
