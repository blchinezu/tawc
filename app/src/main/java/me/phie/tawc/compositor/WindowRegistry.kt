package me.phie.tawc.compositor

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class OpenWindow(
    val activityId: String,
    val title: String,
    val appId: String,
    val desktopId: String,
    val desktopName: String,
    val iconPath: String,
    /** The distro its process runs in, or empty when unknown. */
    val installId: String,
    val focused: Boolean,
    val fullscreen: Boolean,
    val lastFocusedAtMillis: Long,
    /** The window's process, or 0 when unknown. */
    val pid: Int = 0,
    val x11: Boolean = false,
    /** Android shows its Activity: in front, in split screen or a pop-up window. */
    val visible: Boolean = false,
)

class WindowRegistry(private val onChange: (List<OpenWindow>) -> Unit = {}) {
    private val records = LinkedHashMap<String, OpenWindow>()
    /** Kept apart: an Activity can be up before its window has a record. */
    private val visible = HashSet<String>()
    private val mutableWindows = MutableStateFlow<List<OpenWindow>>(emptyList())

    val windows: StateFlow<List<OpenWindow>> = mutableWindows.asStateFlow()

    fun get(activityId: String): OpenWindow? = records[activityId]

    fun updateMetadata(
        activityId: String,
        title: String,
        appId: String,
        desktopId: String,
        desktopName: String,
        iconPath: String,
        installId: String,
        pid: Int = 0,
        x11: Boolean = false,
    ): OpenWindow {
        val old = records[activityId]
        val next = old?.copy(
            title = title,
            appId = appId,
            desktopId = desktopId,
            desktopName = desktopName,
            iconPath = iconPath,
            installId = installId,
            pid = pid,
            x11 = x11,
        ) ?: OpenWindow(
            activityId = activityId,
            title = title,
            appId = appId,
            desktopId = desktopId,
            desktopName = desktopName,
            iconPath = iconPath,
            installId = installId,
            focused = false,
            fullscreen = false,
            lastFocusedAtMillis = 0L,
            pid = pid,
            x11 = x11,
        )
        records[activityId] = next
        publish()
        return next
    }

    fun setFocused(activityId: String, focused: Boolean, nowMillis: Long) {
        records.putIfAbsent(activityId, emptyWindow(activityId))
        if (focused) {
            for ((id, window) in records) {
                records[id] = window.copy(focused = id == activityId)
            }
        } else {
            val old = records[activityId] ?: return
            records[activityId] = old.copy(focused = false)
        }
        if (focused) {
            records[activityId]?.let { records[activityId] = it.copy(lastFocusedAtMillis = nowMillis) }
        }
        publish()
    }

    fun setFullscreen(activityId: String, fullscreen: Boolean) {
        val old = records[activityId] ?: emptyWindow(activityId)
        records[activityId] = old.copy(fullscreen = fullscreen)
        publish()
    }

    fun setVisible(activityId: String, shown: Boolean) {
        val changed = if (shown) visible.add(activityId) else visible.remove(activityId)
        if (changed && activityId in records) publish()
    }

    fun remove(activityId: String) {
        if (records.remove(activityId) != null) publish()
    }

    fun clear() {
        if (records.isEmpty()) return
        records.clear()
        publish()
    }

    private fun publish() {
        val windows = records.values.map { it.copy(visible = it.activityId in visible) }.sortedWith(
            compareByDescending<OpenWindow> { it.focused }
                .thenByDescending { it.lastFocusedAtMillis }
                .thenBy { it.title.ifEmpty { it.desktopName.ifEmpty { it.appId } }.lowercase() }
        )
        mutableWindows.value = windows
        onChange(windows)
    }

    private fun emptyWindow(activityId: String) = OpenWindow(
        activityId = activityId,
        title = "",
        appId = "",
        desktopId = "",
        desktopName = "",
        iconPath = "",
        installId = "",
        focused = false,
        fullscreen = false,
        lastFocusedAtMillis = 0L,
    )
}
