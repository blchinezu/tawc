# Firefox (rapid release) from Debian. Ubuntu's firefox package is a snap stub
# (and snapd can't work here), so on Ubuntu it comes from Mozilla's apt repo,
# pinned above Ubuntu's stub, and not together with the other apps.
if [ "$(tawc_os_id)" = ubuntu ]; then
    tawc_write_file /etc/apt/preferences.d/mozilla <<'PIN'
Package: firefox*
Pin: origin packages.mozilla.org
Pin-Priority: 1000
PIN
    tawc_apt_repo mozilla https://packages.mozilla.org/apt/repo-signing-key.gpg 'Types: deb
URIs: https://packages.mozilla.org/apt
Suites: mozilla
Components: main'
fi
packages_debian=(firefox libnotify4)
tawc_install firefox
tawc_browser_codecs /usr/lib/firefox/libxul.so || tawc_note "No H.264 video support yet; TAWC tries again when the browser starts."
tawc_browser_notifications || tawc_note "No notifications from this browser yet; TAWC tries again when it starts."
