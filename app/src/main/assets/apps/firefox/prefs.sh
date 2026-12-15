# Firefox defaults TAWC adds (the user can still change them in about:config).
# Keep compiled shaders on disk: about 0.3 s sooner to the first paint on a
# warm start. Firefox turns this on by itself only on Windows and Android.
tawc_write_file /usr/lib/firefox/browser/defaults/preferences/tawc.js <<'PREFS'
pref("gfx.webrender.program-binary-disk", true);
PREFS
