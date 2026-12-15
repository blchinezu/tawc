# The defaults file firefox's install script wrote.
if [ ! -e /usr/bin/firefox ]; then
    rm -f /usr/lib/firefox/browser/defaults/preferences/tawc.js
    rmdir -p /usr/lib/firefox/browser/defaults/preferences 2>/dev/null || true
fi
