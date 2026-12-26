# LibreOffice parts. Each catalog app installs one part (Writer, Calc, Impress,
# Draw) and records it in /etc/tawc/libreoffice/. The launchers of parts nobody
# picked (Start Center, Math, Base, Draw that Impress pulls in on Debian, all of
# Arch's single package) are hidden by NoDisplay copies in
# /usr/local/share/applications, which come before /usr/share in the lookup.
TAWC_LO_PARTS=/etc/tawc/libreoffice
TAWC_LO_HIDDEN=/usr/local/share/applications

# tawc_lo_install PART PKG...: install PKG..., then show PART's launcher.
tawc_lo_install() {
    local part=$1 f p
    shift
    # A suite the single LibreOffice app (before 1.40.0) installed keeps the
    # four launchers it showed. Not one that only came with this run.
    if [ ! -d "$TAWC_LO_PARTS" ]; then
        mkdir -p "$TAWC_LO_PARTS"
        for p in writer calc impress draw; do
            f=/usr/share/applications/libreoffice-$p.desktop
            if [ -e "$f" ] && tawc_was_there 'libreoffice-.*'; then : >"$TAWC_LO_PARTS/$p"; fi
        done
    fi
    tawc_install "$@"
    : >"$TAWC_LO_PARTS/$part"
    tawc_lo_refresh
}

# Hide the launcher of every part not in /etc/tawc/libreoffice/, show the
# others, and drop copies whose launcher is gone.
tawc_lo_refresh() {
    local f name part out
    for f in /usr/share/applications/libreoffice-*.desktop; do
        [ -f "$f" ] || continue
        name=${f##*/}
        part=${name#libreoffice-}
        part=${part%.desktop}
        out=$TAWC_LO_HIDDEN/$name
        if [ -e "$TAWC_LO_PARTS/$part" ] || grep -qx 'NoDisplay=true' "$f"; then
            if tawc_lo_ours "$out"; then rm -f "$out"; fi
        elif [ ! -e "$out" ] || tawc_lo_ours "$out"; then
            mkdir -p "$TAWC_LO_HIDDEN"
            sed -e '/^NoDisplay=/d' \
                -e '/^\[Desktop Entry\]$/a X-TAWC-Hidden=true' \
                -e '/^\[Desktop Entry\]$/a NoDisplay=true' "$f" >"$out.tmp"
            mv "$out.tmp" "$out"
        fi
    done
    for out in "$TAWC_LO_HIDDEN"/libreoffice-*.desktop; do
        if tawc_lo_ours "$out" && [ ! -e "/usr/share/applications/${out##*/}" ]; then rm -f "$out"; fi
    done
}

# A hidden copy this script wrote (not one the user made).
tawc_lo_ours() { [ -f "$1" ] && grep -qx 'X-TAWC-Hidden=true' "$1"; }
