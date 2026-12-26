# Firefox from the Arch repos.
packages=(firefox libnotify)
tawc_install "${packages[@]}"
tawc_browser_notifications || tawc_note "No notifications from this browser yet; TAWC tries again when it starts."
