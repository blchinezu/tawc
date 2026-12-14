# VLC. Arch splits it into plugin packages: vlc brings the Qt 6 interface and
# the base plugins; ffmpeg (most codecs), freetype and ass (subtitles) are extra.
# qt6-base already has the Wayland plugin and the GTK platform theme.
tawc_install vlc vlc-plugin-ffmpeg vlc-plugin-freetype vlc-plugin-ass
# The vlc launcher exits when geteuid() is 0 (its only geteuid call).
tawc_allow_root vlc /usr/bin/vlc geteuid getppid
