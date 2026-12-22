# The launcher easyeffects' install script put on PATH.
[ -e /usr/bin/easyeffects ] || rm -f /usr/local/bin/easyeffects
# The copy that hides Calf's icon.
f=/usr/local/share/applications/calf.desktop
[ -e /usr/share/applications/calf.desktop ] || ! grep -qsx 'X-TAWC-Hidden=true' $f || rm -f $f
