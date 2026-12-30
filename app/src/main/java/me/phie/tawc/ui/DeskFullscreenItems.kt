package me.phie.tawc.ui

import android.content.Context
import me.phie.tawc.DeskFullscreen
import me.phie.tawc.R

/** The choices of [DeskFullscreen] for a [ChoiceDropdown], in Settings and in Battery and display. */
fun Context.deskFullscreenItems(): List<ChoiceDropdown.Item<DeskFullscreen>> = DeskFullscreen.entries.map {
    val (name, detail) = when (it) {
        DeskFullscreen.OFF -> R.string.start_fullscreen_off to R.string.desk_fullscreen_off_detail
        DeskFullscreen.BARS -> R.string.start_fullscreen_bars to R.string.start_fullscreen_bars_detail
        DeskFullscreen.APP -> R.string.start_fullscreen_app to R.string.desk_fullscreen_app_detail
    }
    ChoiceDropdown.Item(it, getString(name), getString(detail))
}
