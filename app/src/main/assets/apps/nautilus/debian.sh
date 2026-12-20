# GNOME Files; gvfs for the trash, dconf-gsettings-backend so settings are saved.
tawc_install nautilus gvfs dconf-gsettings-backend
# Nautilus exits when getuid() is 0. Its other getuid calls only name trash
# folders on removable drives and add "(You)" to the owner.
tawc_allow_root nautilus /usr/bin/nautilus getuid getpid
. ./thumbnails.sh
