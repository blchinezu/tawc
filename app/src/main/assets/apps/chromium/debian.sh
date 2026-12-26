# Chromium from Debian. The launcher adds --no-sandbox (we run as root).
packages=(chromium)
tawc_install "${packages[@]}"
