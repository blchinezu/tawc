# Xtigervnc doesn't start from a TAWC terminal

Debian's `Xtigervnc` ends with `undefined symbol: glGetDoublev`: it finds TAWC's `libGL.so.1` (`gl-shims`, first in `LD_LIBRARY_PATH`), which covers GLES and lacks that desktop GL function. Seen on 2026-12-25 while testing Remmina. `env -u LD_LIBRARY_PATH Xtigervnc ...` works.
