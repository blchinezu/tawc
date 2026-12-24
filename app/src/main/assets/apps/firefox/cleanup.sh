# The defaults files TAWC wrote (FirefoxDefaults.kt).
if [ ! -e /usr/bin/firefox ]; then
    rm -f /usr/lib/firefox/browser/defaults/preferences/tawc.js /usr/lib/firefox/browser/defaults/preferences/tawc-browser.js
    rmdir -p /usr/lib/firefox/browser/defaults/preferences 2>/dev/null || true
fi
