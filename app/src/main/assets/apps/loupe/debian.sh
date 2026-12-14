# GNOME image viewer. glycin runs its image loaders without the bubblewrap
# sandbox when bwrap cannot create namespaces, as on Android.
tawc_install loupe dconf-gsettings-backend
