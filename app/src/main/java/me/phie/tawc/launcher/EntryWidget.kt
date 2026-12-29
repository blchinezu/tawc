package me.phie.tawc.launcher

import android.app.ActivityManager
import android.app.PendingIntent
import android.app.WallpaperColors
import android.app.WallpaperManager
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import me.phie.tawc.R
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import kotlin.concurrent.thread

/**
 * A program on the home screen without a tile behind its icon. Android
 * gives every icon there one: launchers put a plain picture on white, and
 * what is see-through in an adaptive one comes out black. A widget is shown
 * as it is, but fits neither the dock nor a folder, so [EntryShortcuts]
 * stays the other choice (notes/launcher.md "Without a background").
 *
 * A tap goes through [ShortcutLaunchActivity], as an icon's does.
 */
class EntryWidget : AppWidgetProvider() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_PINNED) return super.onReceive(context, intent)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0)
        val ref = intent.getStringExtra(EXTRA_REF) ?: return
        if (id == 0) return
        prefs(context).edit { putString(key(id), "$ref\n${intent.getStringExtra(EXTRA_LABEL).orEmpty()}") }
        inBackground(context) { draw(it, listOf(id)) }
    }

    /** After a restart of the device and an update of TAWC. */
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) =
        inBackground(context) { draw(it, ids.toList()) }

    override fun onDeleted(context: Context, ids: IntArray) =
        prefs(context).edit { ids.forEach { remove(key(it)) } }

    private fun inBackground(context: Context, work: (Context) -> Unit) {
        val pending = goAsync()
        thread(name = "tawc-home-widget") {
            try {
                work(context.applicationContext)
            } catch (e: Exception) {
                Log.w(TAG, "home screen widget failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "tawc"
        private const val ACTION_PINNED = "me.phie.tawc.HOME_WIDGET_PINNED"
        private const val EXTRA_REF = "entry"
        private const val EXTRA_LABEL = "label"
        private const val KEY_LAST = "last_choice"
        /** Of an icon whose program is gone. */
        private const val FADED = 90

        private fun prefs(context: Context) = context.getSharedPreferences("home_widgets", Context.MODE_PRIVATE)
        private fun key(id: Int) = "widget_$id"
        private fun manager(context: Context): AppWidgetManager? = AppWidgetManager.getInstance(context)

        fun isSupported(context: Context) = manager(context)?.isRequestPinAppWidgetSupported == true

        /** What the user chose last: this or a normal icon. */
        fun isPreferred(context: Context) = prefs(context).getBoolean(KEY_LAST, true)
        fun setPreferred(context: Context, preferred: Boolean) = prefs(context).edit { putBoolean(KEY_LAST, preferred) }

        /** The widgets that are on a home screen now, with entry ([EntryShortcuts.shortcutId]) and name. */
        private fun all(context: Context): Map<Int, Pair<String, String>> {
            val ids = manager(context)?.getAppWidgetIds(ComponentName(context, EntryWidget::class.java)) ?: return emptyMap()
            val prefs = prefs(context)
            return ids.toList().mapNotNull { id -> prefs.getString(key(id), null)?.let { id to parse(it) } }.toMap()
        }

        internal fun parse(saved: String): Pair<String, String> = saved.substringBefore('\n') to saved.substringAfter('\n', "")

        /** The name [desktopId]'s widget has, or null if there is none. */
        fun nameOf(context: Context, installId: String, desktopId: String): String? =
            all(context).values.firstOrNull { it.first == EntryShortcuts.shortcutId(installId, desktopId) }?.second

        /** Asks the launcher to add [entry], or renames the widget it has. Off the main thread. */
        fun requestPin(context: Context, inst: Installation, entry: LauncherEntry, label: String): EntryShortcuts.PinResult {
            val ref = EntryShortcuts.shortcutId(inst.id, entry.id)
            val present = all(context).filterValues { it.first == ref }.keys
            if (present.isNotEmpty()) {
                prefs(context).edit { present.forEach { putString(key(it), "$ref\n$label") } }
                draw(context, present)
                return EntryShortcuts.PinResult.UPDATED
            }
            val manager = manager(context)
            if (manager?.isRequestPinAppWidgetSupported != true) return EntryShortcuts.PinResult.UNSUPPORTED
            // The launcher adds the widget's number.
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val done = PendingIntent.getBroadcast(
                context, 0,
                Intent(context, EntryWidget::class.java).setAction(ACTION_PINNED).putExtra(EXTRA_REF, ref).putExtra(EXTRA_LABEL, label),
                PendingIntent.FLAG_UPDATE_CURRENT or mutable,
            )
            val preview = android.os.Bundle().apply {
                putParcelable(AppWidgetManager.EXTRA_APPWIDGET_PREVIEW, views(context, entry, label))
            }
            val asked = manager.requestPinAppWidget(ComponentName(context, EntryWidget::class.java), preview, done)
            return if (asked) EntryShortcuts.PinResult.REQUESTED else EntryShortcuts.PinResult.UNSUPPORTED
        }

        /** [desktopId]'s icon changed. Off the main thread. */
        fun refresh(context: Context, installId: String, desktopId: String) {
            val ref = EntryShortcuts.shortcutId(installId, desktopId)
            draw(context, all(context).filterValues { it.first == ref }.keys)
        }

        /** The programs that [match] are gone: their widgets fade, and say so when tapped. */
        fun fade(context: Context, match: (ref: String) -> Boolean) {
            val ids = all(context).filterValues { match(it.first) }.keys
            if (ids.isEmpty()) return
            val faded = RemoteViews(context.packageName, R.layout.home_icon).apply { setInt(R.id.home_icon, "setImageAlpha", FADED) }
            manager(context)?.partiallyUpdateAppWidget(ids.toIntArray(), faded)
        }

        /** Scans the distros of [ids]. */
        private fun draw(context: Context, ids: Collection<Int>) {
            if (ids.isEmpty()) return
            val manager = manager(context) ?: return
            val prefs = prefs(context)
            val saved = ids.mapNotNull { id -> prefs.getString(key(id), null)?.let { id to parse(it) } }
            for ((installId, widgets) in saved.groupBy { (_, it) -> EntryShortcuts.splitShortcutId(it.first)?.first }) {
                val inst = installId?.let { InstallationStore(context).load(it) }
                    ?.takeIf { it.state == Installation.State.READY }
                val entries = inst?.let { LauncherEntry.list(context, it) }.orEmpty().associateBy { it.id }
                for ((id, widget) in widgets) {
                    val (ref, label) = widget
                    val desktopId = EntryShortcuts.splitShortcutId(ref)?.second ?: continue
                    val views = views(context, entries[desktopId], label)
                    views.setOnClickPendingIntent(android.R.id.background, launch(context, id, installId.orEmpty(), desktopId, label))
                    manager.updateAppWidget(id, views)
                }
            }
        }

        private fun launch(context: Context, id: Int, installId: String, desktopId: String, label: String) =
            PendingIntent.getActivity(
                context, id,
                EntryShortcuts.launchIntent(context, installId, desktopId, label).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        /** [entry] null: it is gone. */
        private fun views(context: Context, entry: LauncherEntry?, label: String): RemoteViews {
            val dark = wantsDarkText(context)
            val size = context.getSystemService(ActivityManager::class.java).launcherLargeIconSize
            return RemoteViews(context.packageName, R.layout.home_icon).apply {
                setImageViewBitmap(R.id.home_icon, icon(context, entry, size, if (dark) DARK else Color.WHITE))
                setInt(R.id.home_icon, "setImageAlpha", if (entry == null) FADED else 255)
                for (view in intArrayOf(R.id.home_label_light, R.id.home_label_dark)) {
                    setTextViewText(view, label)
                    setTextViewTextSize(view, TypedValue.COMPLEX_UNIT_PX, size * LABEL_SIZE)
                    setViewPadding(view, 0, (size * LABEL_GAP).toInt(), 0, 0)
                }
                setViewVisibility(R.id.home_label_light, if (dark) View.GONE else View.VISIBLE)
                setViewVisibility(R.id.home_label_dark, if (dark) View.VISIBLE else View.GONE)
                setContentDescription(android.R.id.background, label)
            }
        }

        private const val DARK = 0xFF212121.toInt()

        /** Of the icon's size, as launchers have it. */
        private const val LABEL_SIZE = 0.23f
        private const val LABEL_GAP = 0.16f

        /** As launchers do for their own labels: by the wallpaper. */
        private fun wantsDarkText(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
            val colors = runCatching {
                context.getSystemService(WallpaperManager::class.java).getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
            }.getOrNull() ?: return false
            return colors.colorHints and WallpaperColors.HINT_SUPPORTS_DARK_TEXT != 0
        }

        /** The icon as the app list shows it ([AppsPane]). */
        private fun icon(context: Context, entry: LauncherEntry?, size: Int, tint: Int): Bitmap {
            val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(out)
            fun put(resId: Int, inset: Int, color: Int?) {
                val d = ContextCompat.getDrawable(context, resId)?.mutate() ?: return
                color?.let { d.setTint(it) }
                d.setBounds(inset, inset, size - inset, size - inset)
                d.draw(canvas)
            }
            val builtin = entry?.builtin?.takeIf { entry.iconPath.isEmpty() }
            val picture = entry?.iconPath?.takeIf { it.isNotEmpty() }?.let { IconLoader.appIcon(it, size) }
            when {
                picture != null -> {
                    val scale = size.toFloat() / maxOf(picture.width, picture.height)
                    val (w, h) = picture.width * scale to picture.height * scale
                    val fit = RectF((size - w) / 2, (size - h) / 2, (size + w) / 2, (size + h) / 2)
                    canvas.drawBitmap(picture, null, fit, Paint(Paint.FILTER_BITMAP_FLAG))
                }
                builtin == null -> put(if (entry?.terminal == true) R.drawable.ic_terminal_fallback else R.drawable.ic_app_fallback, 0, null)
                builtin.fullColorIcon -> put(builtin.iconRes, 0, null)
                builtin.opensTerminal -> {
                    put(R.drawable.builtin_icon_bg, 0, null)
                    put(builtin.iconRes, size / 4, Color.WHITE)
                }
                else -> put(builtin.iconRes, size / 8, tint)
            }
            return out
        }
    }
}
