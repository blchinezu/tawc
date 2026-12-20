# Qt 5 GUI programs don't start on the libhybris backend

Seen on the Lenovo tablet (Debian sid, TAWC 1.39.1, 2026-12-20) while testing IBus with a small PyQt5 program: importing `PyQt5.QtWidgets` fails with

```
ImportError: /usr/lib/aarch64-linux-gnu/libQt5Gui.so.5: undefined symbol: glMatrixMode
```

Debian's `libQt5Gui.so.5` (5.15, desktop OpenGL) links `libGL.so.1` and needs fixed-function entry points such as `glMatrixMode`. On the libhybris backend `RootfsEnv` puts `/usr/lib/hybris/gl-shims/` first on `LD_LIBRARY_PATH`, where `libGL.so.1` is the GLESv2 shim (`scripts/build-libhybris.sh` "GL shims", `deps/libhybris-shims/`), which exports GLES and NULL GLX stubs only. So every Qt 5 GUI program fails to load, not just this one; Qt 6 is built against GLES or resolves GL at run time and starts.

Workaround: Graphics "CPU" for the program (or `env -u LD_LIBRARY_PATH`), which leaves `libGL.so.1` to the distro's Mesa.

Fix idea: export the legacy desktop-GL entry points Qt 5 links (`glMatrixMode`, `glLoadMatrixf` and friends) from the shim as no-op stubs, like the GLX ones, so the library loads; Qt 5 widgets draw with the raster engine and never call them unless a program uses `QGLWidget` or the old pipeline.
