package me.phie.tawc.launcher

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.PersistableBundle
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import me.phie.tawc.R
import me.phie.tawc.Settings
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore

/**
 * Pinned home-screen shortcuts for launcher entries.
 *
 * The shortcut intent carries only `(installId, desktopId)` plus a label
 * for error dialogs — never the Exec string. [ShortcutLaunchActivity]
 * re-resolves the entry at tap time, so pins stay current when the
 * `.desktop` file changes and the system's shortcut store never holds an
 * executable command.
 */
object EntryShortcuts {

    /** Stable id so re-pinning the same entry updates the existing pin
     *  instead of creating a duplicate. */
    fun shortcutId(installId: String, desktopId: String) = "$installId/$desktopId"

    /**
     * Inverse of [shortcutId], for bulk operations on the system's pin
     * list (e.g. disabling a distro's pins on uninstall). Install ids
     * cannot contain `/` ([Installation.isValidId]), desktop ids could,
     * so split at the first one. Null for a malformed id.
     */
    fun splitShortcutId(id: String): Pair<String, String>? {
        val slash = id.indexOf('/')
        if (slash <= 0 || slash == id.length - 1) return null
        return id.substring(0, slash) to id.substring(slash + 1)
    }

    enum class PinResult {
        /** System pin sheet shown; the launcher takes it from here. */
        REQUESTED,
        /** Id was already pinned — refreshed label/icon in place. */
        UPDATED,
        /** Launcher has no pinned-shortcut support (rare: custom launchers). */
        UNSUPPORTED,
    }

    /** What the user chose for an icon. [background]: opaque; launchers
     *  give every icon a tile, so a see-through one would come out white. */
    data class Pin(val name: String, val background: Int = DEFAULT_BACKGROUND)

    /** [desktopId]'s icon on the home screen, or null if it has none. */
    fun pinned(context: Context, installId: String, desktopId: String): Pin? =
        ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
            .firstOrNull { it.id == shortcutId(installId, desktopId) && it.isEnabled }
            ?.let(::pinOf)

    private fun pinOf(info: ShortcutInfoCompat) =
        Pin(info.shortLabel.toString(), info.extras?.getInt(EXTRA_BACKGROUND, DEFAULT_BACKGROUND) ?: DEFAULT_BACKGROUND)

    /**
     * Ask the system launcher to pin [entry] on the home screen as
     * [pin]; the system sheet handles placement/confirmation. An
     * already-pinned id is updated in place instead; re-requesting would duplicate the
     * workspace icon on launchers that don't dedupe (Pixel launcher
     * does not). Decodes the entry icon, so call off the main thread.
     */
    fun requestPin(context: Context, inst: Installation, entry: LauncherEntry, pin: Pin): PinResult {
        if (!ShortcutManagerCompat.isRequestPinShortcutSupported(context)) {
            return PinResult.UNSUPPORTED
        }
        val info = shortcut(context, inst.id, entry, pin)
        val pinned = ShortcutManagerCompat
            .getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
            .any { it.id == info.id }
        return if (pinned) {
            // Re-enable first: the pin may have been disabled by an
            // uninstall ([disablePinsFor]) and the install id since
            // reused. No-op for an already-enabled shortcut.
            ShortcutManagerCompat.enableShortcuts(context, listOf(info))
            ShortcutManagerCompat.updateShortcuts(context, listOf(info))
            PinResult.UPDATED
        } else {
            ShortcutManagerCompat.requestPinShortcut(context, info, null)
            PinResult.REQUESTED
        }
    }

    private fun shortcut(context: Context, installId: String, entry: LauncherEntry, pin: Pin): ShortcutInfoCompat {
        // Shortcut intents require an action; the extras are the payload.
        val intent = Intent(context, ShortcutLaunchActivity::class.java)
            .setAction(Intent.ACTION_VIEW)
            .putExtra(ShortcutLaunchActivity.EXTRA_INSTALL_ID, installId)
            .putExtra(ShortcutLaunchActivity.EXTRA_DESKTOP_ID, entry.id)
            .putExtra(ShortcutLaunchActivity.EXTRA_LABEL, pin.name)
        return ShortcutInfoCompat.Builder(context, shortcutId(installId, entry.id))
            .setShortLabel(pin.name)
            .setIcon(pinIcon(context, entry, pin.background))
            .setIntent(intent)
            .setExtras(PersistableBundle().apply { putInt(EXTRA_BACKGROUND, pin.background) })
            .build()
    }

    /**
     * Once per [PIN_LOOK]: draw the pins from before it again, with the
     * names and colors they have. Scans their distros; call off the main
     * thread.
     */
    fun redrawPins(context: Context) {
        if (Settings.pinLook >= PIN_LOOK) return
        // 1.73.4 could add widgets instead; Android took them away with the update.
        context.deleteSharedPreferences("home_widgets")
        val pins = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
            .filter { it.isEnabled }
            .mapNotNull { info -> splitShortcutId(info.id)?.let { (installId, desktopId) -> Triple(installId, desktopId, pinOf(info)) } }
            .groupBy { it.first }
        val installs = InstallationStore(context).list().filter { it.state == Installation.State.READY }
        val infos = installs.filter { it.id in pins }.flatMap { inst ->
            val entries = LauncherEntry.list(context, inst).associateBy { it.id }
            pins.getValue(inst.id).mapNotNull { (_, desktopId, pin) ->
                val entry = LauncherEntry.Builtin.fromId(desktopId)?.let { LauncherEntry.builtinIn(context, inst, it) } ?: entries[desktopId]
                entry?.let { shortcut(context, inst.id, it, pin) }
            }
        }
        if (infos.isEmpty() || ShortcutManagerCompat.updateShortcuts(context, infos)) Settings.pinLook = PIN_LOOK
    }

    /**
     * Pins of tiles keep the label they were pinned with: bring the ones
     * with a tile's old name up to date ([FORMER_TILE_NAMES]); any other
     * name is the user's. Cheap when nothing changed; call off the main
     * thread.
     */
    fun refreshBuiltinPins(context: Context) {
        val infos = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED).mapNotNull { info ->
            val (installId, desktopId) = splitShortcutId(info.id) ?: return@mapNotNull null
            val kind = LauncherEntry.Builtin.fromId(desktopId) ?: return@mapNotNull null
            if (info.shortLabel.toString() !in FORMER_TILE_NAMES) return@mapNotNull null
            shortcut(context, installId, LauncherEntry.builtin(context, kind), pinOf(info).copy(name = context.getString(kind.nameRes)))
        }
        if (infos.isNotEmpty()) ShortcutManagerCompat.updateShortcuts(context, infos)
    }

    /**
     * Disable every pinned shortcut belonging to [installId]; launchers
     * grey the pin out and show [message] on tap. Called after a
     * successful uninstall — a stale pin would otherwise survive
     * forever and, worse, silently launch into a *different* distro
     * later installed under the same id. Re-pinning after a reinstall
     * re-enables ([requestPin]).
     */
    fun disablePinsFor(context: Context, installId: String, message: String) =
        disablePins(context, message) { splitShortcutId(it)?.first == installId }

    /** Disable [desktopId]'s pin in [installId], if there is one: a
     *  deleted shortcut's pin shows [message] instead of a launch error.
     *  Re-creating the entry under the same id and re-pinning re-enables
     *  it ([requestPin]). */
    fun disablePin(context: Context, installId: String, desktopId: String, message: String) =
        disablePins(context, message) { it == shortcutId(installId, desktopId) }

    private fun disablePins(context: Context, message: String, match: (id: String) -> Boolean) {
        val ids = ShortcutManagerCompat
            .getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
            .mapNotNull { info -> info.id.takeIf(match) }
        if (ids.isNotEmpty()) ShortcutManagerCompat.disableShortcuts(context, ids, message)
    }

    /** [entry]'s icon on [background], for the home screen. Decodes; call off the main thread. */
    fun pinIcon(context: Context, entry: LauncherEntry, background: Int): IconCompat {
        val builtin = entry.builtin?.takeIf { entry.iconPath.isEmpty() }
        val own = when {
            builtin == null -> pinBitmap(entry.iconPath, background)
            // A logo, like a scanned app's icon.
            builtin.fullColorIcon -> drawablePinBitmap(context, builtin.iconRes, background)
            // About the size of a terminal entry's fallback: a bare glyph
            // at full safe-zone size reads far heavier than other pins.
            else -> drawablePinBitmap(context, builtin.iconRes, background, glyphColor(background), BUILTIN_GLYPH_SCALE)
        }
        // No usable entry icon → same fallbacks as the launcher list:
        // ">_" badge for terminal entries, the neutral window glyph
        // otherwise. Not the TAWC app icon: a pinned icon-less app would
        // then be indistinguishable from TAWC itself on the home screen.
        val fallbackRes =
            if (entry.terminal) R.drawable.ic_terminal_fallback else R.drawable.ic_app_fallback
        val bmp = own ?: drawablePinBitmap(context, fallbackRes, background)
        return if (bmp != null) IconCompat.createWithAdaptiveBitmap(bmp)
        else IconCompat.createWithResource(context, R.mipmap.ic_launcher)
    }

    /** White, or black where that would be hard to see. */
    internal fun glyphColor(background: Int): Int {
        val light = 299 * (background shr 16 and 0xFF) + 587 * (background shr 8 and 0xFF) + 114 * (background and 0xFF)
        return if (light > 150_000) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
    }

    /** `#RRGGBB` or `#RGB`, with or without the `#`; null for anything else. */
    internal fun parseColor(text: String): Int? {
        val hex = text.trim().removePrefix("#")
        val full = if (hex.length == 3) hex.map { "$it$it" }.joinToString("") else hex
        if (full.length != 6 || full.any { it.digitToIntOrNull(16) == null }) return null
        return full.toInt(16) or 0xFF000000.toInt()
    }

    internal fun colorText(color: Int): String = "#%06X".format(color and 0xFFFFFF)

    /**
     * The entry icon centered on a [background] square for
     * [IconCompat.createWithAdaptiveBitmap] (masks correctly on every
     * launcher shape), or null when the icon is missing/undecodable.
     */
    private fun pinBitmap(iconPath: String, background: Int): Bitmap? {
        if (iconPath.isEmpty()) return null
        val src = IconLoader.appIcon(iconPath, PIN_BITMAP_PX * 2 / 3) ?: return null
        return pinCanvas(background, src.width, src.height) { canvas, fit ->
            canvas.drawBitmap(src, null, fit, Paint(Paint.FILTER_BITMAP_FLAG))
        }
    }

    /** A drawable resource rendered like a decoded entry icon: centered
     *  in the adaptive-bitmap safe zone on [background], [tint]ed if set. */
    private fun drawablePinBitmap(
        context: Context,
        resId: Int,
        background: Int,
        tint: Int? = null,
        scale: Float = 1f,
    ): Bitmap? {
        val d = ContextCompat.getDrawable(context, resId)?.mutate() ?: return null
        tint?.let { d.setTint(it) }
        return pinCanvas(background, d.intrinsicWidth, d.intrinsicHeight) { canvas, fit ->
            val dx = (fit.width() * (1 - scale) / 2).toInt()
            val dy = (fit.height() * (1 - scale) / 2).toInt()
            fit.inset(dx, dy)
            d.bounds = fit
            d.draw(canvas)
        }
    }

    /** [PIN_BITMAP_PX]² adaptive bitmap on [background] with [draw]
     *  targeting the safe-zone fit rect ([pinIconFit]); null for
     *  degenerate source sizes. */
    private fun pinCanvas(
        background: Int,
        srcW: Int,
        srcH: Int,
        draw: (Canvas, Rect) -> Unit,
    ): Bitmap? {
        val fit = pinIconFit(PIN_BITMAP_PX, srcW, srcH) ?: return null
        val out = Bitmap.createBitmap(PIN_BITMAP_PX, PIN_BITMAP_PX, Bitmap.Config.ARGB_8888)
        out.eraseColor(background)
        draw(Canvas(out), Rect(fit[0], fit[1], fit[2], fit[3]))
        return out
    }

    /**
     * Destination rect `[l, t, r, b]` fitting a srcW×srcH icon into a
     * canvasPx² adaptive bitmap: centered, aspect preserved, longer edge
     * scaled to 2/3 of the canvas — launchers mask adaptive icons to
     * roughly the middle two-thirds ("safe zone"), so anything bigger
     * risks clipping. Null for degenerate sizes (caller falls back to
     * the app icon). IntArray rather than [Rect] so JVM unit tests can
     * exercise it without Android framework stubs.
     */
    internal fun pinIconFit(canvasPx: Int, srcW: Int, srcH: Int): IntArray? {
        if (canvasPx <= 0 || srcW <= 0 || srcH <= 0) return null
        val content = canvasPx * 2 / 3
        val w = if (srcW >= srcH) content else content * srcW / srcH
        val h = if (srcW >= srcH) content * srcH / srcW else content
        if (w <= 0 || h <= 0) return null
        val l = (canvasPx - w) / 2
        val t = (canvasPx - h) / 2
        return intArrayOf(l, t, l + w, t + h)
    }

    /** What Terminal and Upgrade packages were called. */
    private val FORMER_TILE_NAMES = setOf("TAWC Term", "Update packages")

    /** Built-in glyphs' share of the safe-zone fit rect. */
    private const val BUILTIN_GLYPH_SCALE = 0.55f

    /** Adaptive-bitmap edge: 108 dp at xxhdpi. */
    private const val PIN_BITMAP_PX = 324

    /** Until 1.73.4 it was a light grey. */
    const val DEFAULT_BACKGROUND = 0xFF000000.toInt()

    /** In the shortcut's own extras, which Android keeps with it. */
    private const val EXTRA_BACKGROUND = "background"

    /** Goes up when pins are to be drawn again: 1 had the rounded
     *  corners of square icons ([IconShape]), 2 has black behind icons. */
    private const val PIN_LOOK = 2
}
