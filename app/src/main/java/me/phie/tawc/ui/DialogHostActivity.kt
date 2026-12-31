package me.phie.tawc.ui

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import me.phie.tawc.R

/** A transparent screen that only shows dialogs, over whatever is in front, in TAWC's look. */
abstract class DialogHostActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Turning dark in there sets the theme again.
        if (ThemeMode.isBlack(this)) theme.applyStyle(R.style.ThemeOverlay_Tawc_Black, true)
    }
}
