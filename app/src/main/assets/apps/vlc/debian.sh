# VLC; its Qt interface is Qt 6 on sid, so the Qt 6 Wayland plugin and the
# GTK platform theme (TAWC sets QT_QPA_PLATFORMTHEME=gtk3).
tawc_install vlc qt6-wayland qt6-gtk-platformtheme
# The vlc launcher exits when geteuid() is 0 (its only geteuid call).
tawc_allow_root vlc /usr/bin/vlc geteuid getppid
