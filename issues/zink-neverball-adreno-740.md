# Neverball crashes with Zink on the S23

2026-12-25, S23 Ultra (Adreno 740, Android 16), Debian sid, the "libhybris+zink (unstable)" environment set by hand. 500 ms after the start: `MESA: error: ZINK: vkCreateGraphicsPipelines failed (VK_ERROR_UNKNOWN)`, then a segmentation fault (exit 139), every time, with and without the shared driver code (`HYBRIS_PATCH_CACHE=`).

Android's log says why the driver refuses: `Failed to link shaders. Error: input slot_6_c3 not declared in output from previous stage`. So the fragment shader Zink makes for one of the game's fixed-function states reads a component that its vertex shader doesn't write; other drivers accept that. Mesa then uses the missing pipeline.

Zink is off by default and marked unstable. Not tried: another Mesa version, `ZINK_DEBUG=noopt`/`nir`, other OpenGL programs.
