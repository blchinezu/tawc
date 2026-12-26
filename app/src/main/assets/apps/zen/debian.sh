# Zen Browser from the official tarball in /opt/zen (it updates itself there),
# plus the system libraries it links against (GTK 3 and a few X11 libs).
packages=(curl xz-utils libgtk-3-0t64 libxcomposite1 libxcursor1 libxdamage1 libxfixes3 libxi6 libxrandr2 libnotify4)
tawc_install "${packages[@]}"
tawc_install_tarball "https://github.com/zen-browser/desktop/releases/latest/download/zen.linux-$(tawc_arch).tar.xz" /opt/zen
ln -sfn /opt/zen/zen /usr/local/bin/zen
tawc_browser_codecs /opt/zen/libxul.so || tawc_note "No H.264 video support yet; TAWC tries again when the browser starts."
tawc_browser_notifications || tawc_note "No notifications from this browser yet; TAWC tries again when it starts."
# Named after Zen's Wayland app id (RemotingName=zen) so windows get its icon.
tawc_write_file /usr/local/share/applications/zen.desktop <<'DESKTOP'
[Desktop Entry]
Type=Application
Name=Zen Browser
GenericName=Web Browser
Comment=Browse the web
Exec=/usr/local/bin/zen %u
Icon=/opt/zen/browser/chrome/icons/default/default128.png
Terminal=false
StartupWMClass=zen
Categories=Network;WebBrowser;
MimeType=text/html;text/xml;application/xhtml+xml;x-scheme-handler/http;x-scheme-handler/https;application/x-xpinstall;application/pdf;application/json;
DESKTOP
