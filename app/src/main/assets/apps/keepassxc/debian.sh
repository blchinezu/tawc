# KeePassXC (Qt 6) with the Qt 6 Wayland plugin and the GTK platform theme
# (TAWC sets QT_QPA_PLATFORMTHEME=gtk3 for light/dark).
packages=(keepassxc qt6-wayland qt6-gtk-platformtheme)
tawc_install "${packages[@]}"
