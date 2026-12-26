package me.phie.tawc.ui

import android.content.Context
import android.widget.RadioGroup

/**
 * An empty radio group that always starts with the choice it is built
 * with. Android would restore its buttons by id when the screen is
 * rebuilt (a new theme, a turned device), and the groups number them
 * alike: the last group's choice ended up in all others.
 */
fun Context.choiceGroup(): RadioGroup = RadioGroup(this).apply {
    orientation = RadioGroup.VERTICAL
    isSaveFromParentEnabled = false
}
