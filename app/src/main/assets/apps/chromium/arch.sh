# Chromium from the Arch repos. The launcher adds --no-sandbox (we run as root).
packages=(chromium)
tawc_install "${packages[@]}"
