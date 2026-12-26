# GNOME image viewer. glycin runs its image loaders without the bubblewrap
# sandbox when bwrap cannot create namespaces, as on Android.
packages=(loupe dconf-gsettings-backend)
tawc_install "${packages[@]}"
