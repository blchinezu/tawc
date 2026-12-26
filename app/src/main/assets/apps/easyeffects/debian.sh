# Easy Effects from Debian. Its effects come from separate plugin packages that
# Debian only recommends, and TAWC installs without recommends: LSP (compressor,
# equalizer, gate, limiter...), Calf, Zam (maximizer) and MDA (loudness). The
# Qt packages are its Wayland window and its GTK (light or dark) colors.
extras="lsp-plugins-lv2 calf-plugins mda-lv2 qt6-wayland qt6-gtk-platformtheme"
new=$(for p in $extras; do tawc_pkg_installed "$p" || echo "$p"; done)
# No packages=(...) line: what the other apps bring has to be there by now.
tawc_install easyeffects zam-plugins-lv2 $extras
# Easy Effects or Qt recommends these, so they stay for it and go with it.
[ -z "$new" ] || apt-mark "${TAWC_APT_OPTS[@]}" auto $new >/dev/null
# Calf's own program needs a JACK server: no icon for it.
case " $(echo $new) " in *" calf-plugins "*)
    [ ! -f /usr/share/applications/calf.desktop ] || [ -e /usr/local/share/applications/calf.desktop ] ||
        sed '/^\[Desktop Entry\]$/a NoDisplay=true\nX-TAWC-Hidden=true' /usr/share/applications/calf.desktop |
        tawc_write_file /usr/local/share/applications/calf.desktop ;;
esac
. ./wrapper.sh
