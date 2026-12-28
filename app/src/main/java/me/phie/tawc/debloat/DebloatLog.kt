package me.phie.tawc.debloat

import android.util.Log
import org.json.JSONObject
import java.io.File

/**
 * What the user switched off here, so that apps a system update brings
 * back can be found and everything can be undone. One for all distros:
 * the apps are Android's.
 */
class DebloatLog(private val file: File) {
    data class Entry(val pkg: String, val action: AppAction, val label: String, val at: Long)

    fun load(): Map<String, Entry> = synchronized(LOCK) {
        if (!file.isFile) return emptyMap()
        runCatching {
            val o = JSONObject(file.readText())
            o.keys().asSequence().mapNotNull { pkg ->
                val e = o.getJSONObject(pkg)
                val action = AppAction.entries.firstOrNull { it.verb == e.optString("action") } ?: return@mapNotNull null
                Entry(pkg, action, e.optString("label", pkg), e.optLong("at"))
            }.associateBy { it.pkg }
        }.onFailure { Log.w("tawc", "debloater: unreadable log", it) }.getOrDefault(emptyMap())
    }

    /** [app] went through [action]; one that undoes drops it. */
    fun note(app: AndroidApp, action: AppAction, now: Long = System.currentTimeMillis()) = change { m ->
        // An app of the user's own is gone for good: nothing to bring back.
        if (action.undoes || (action == AppAction.UNINSTALL && !app.system)) m.remove(app.pkg)
        else m[app.pkg] = Entry(app.pkg, action, app.label, now)
    }

    fun forget(pkgs: Collection<String>) = change { m -> pkgs.forEach(m::remove) }

    private fun change(edit: (MutableMap<String, Entry>) -> Unit) = synchronized(LOCK) {
        val m = LinkedHashMap(load())
        edit(m)
        val o = JSONObject()
        for (e in m.values) {
            o.put(e.pkg, JSONObject().put("action", e.action.verb).put("label", e.label).put("at", e.at))
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".new")
        tmp.writeText(o.toString())
        tmp.renameTo(file)
        Unit
    }

    companion object {
        private val LOCK = Any()

        fun of(context: android.content.Context) = DebloatLog(File(context.filesDir, "debloater/log.json"))

        /** The apps in [log] that are on again although nobody here did that. */
        fun cameBack(log: Map<String, Entry>, apps: List<AndroidApp>): List<AndroidApp> =
            apps.filter { it.pkg in log && it.kept == null && it.state == AndroidApp.State.ON }
    }
}
