# Audacity (Audacity 4 is Qt 6: add the GTK platform theme, which TAWC uses for
# light/dark through QT_QPA_PLATFORMTHEME=gtk3).
packages=(audacity qt6-gtk-platformtheme)
tawc_install "${packages[@]}"
. ./wrapper.sh
