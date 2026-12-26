package me.phie.tawc

import android.content.Context
import android.system.Os

/**
 * TAWC's own process environment, from which the native side and its
 * libraries take their paths. Nothing here reaches a guest: spawns clear it.
 *
 * Written once, before the app starts a thread, and never again. Java's
 * `ProcessBuilder.environment()` counts the variables and then copies them,
 * without a lock, and a write in between aborts the app ("length=66;
 * index=66"). Replacing a value does it too: Android's setenv puts the new
 * string in place before it is filled in, and one without a "=" isn't
 * counted. AppEnvironmentTest looks for writes anywhere else.
 */
internal object AppEnvironment {
    /** [path] is the PATH that Android gave the app. */
    fun variables(paths: AppPaths, nativeLibraryDir: String, path: String?): Map<String, String> = mapOf(
        // compositor/src/app_paths.rs
        "TAWC_APP_DATA_DIR" to paths.dataDir.absolutePath,
        "TAWC_APP_FILES_DIR" to paths.filesDir.absolutePath,
        "TAWC_APP_SHARE_DIR" to paths.shareDir.absolutePath,
        "TAWC_DISTROS_DIR" to paths.distrosDir.absolutePath,
        "TAWC_XWAYLAND_DIR" to paths.xwaylandDir.absolutePath,
        "TAWC_XWAYLAND_RUNTIME_DIR" to paths.xwaylandRuntimeDir.absolutePath,
        "TAWC_XKB_CONFIG_ROOT" to paths.xkbDir.absolutePath,
        // Xwayland's LD_LIBRARY_PATH: its bionic linker finds the DT_NEEDED
        // libs (libX11.so, libxcb.so, ...) there, in apk_data_file context.
        "TAWC_NATIVE_LIB_DIR" to nativeLibraryDir,
        // smithay's X11 sockets, instead of /tmp.
        "TAWC_XWL_RUNTIME_DIR" to paths.xwaylandRuntimeDir.absolutePath,
        // smithay runs `Xwayland` from PATH.
        "PATH" to listOfNotNull(paths.xwaylandDir.absolutePath + "/bin", path?.ifEmpty { null }).joinToString(":"),
        // libxkbcommon.
        "XKB_CONFIG_ROOT" to paths.xkbDir.absolutePath,
        // smithay writes the keymap to a file here for wl_keyboard before
        // version 7, else to /tmp, which an app can't. Without the keymap it
        // skips wl_keyboard.enter, GTK never activates its input method and
        // text-input.enable never comes.
        "XDG_RUNTIME_DIR" to paths.dataDir.absolutePath,
    )

    /** The first thing in [TawcApplication.onCreate]. */
    fun prepare(app: Context) {
        for ((name, value) in variables(AppPaths.from(app), app.applicationInfo.nativeLibraryDir, System.getenv("PATH")))
            Os.setenv(name, value, true)
    }
}
