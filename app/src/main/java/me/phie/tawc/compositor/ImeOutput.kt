package me.phie.tawc.compositor

import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager

/**
 * Outbound calls into [InputMethodManager] from the compositor and from
 * [TawcInputConnection]. Extracted so tests can swap a recording impl in
 * via the broker `test-init` action — that replaces the production
 * [RealImeOutput] (which wakes up Gboard / OpenBoard / AOSP-latin / …) with
 * one that never touches the system IME.
 *
 * Why this matters for tests: `updateSelection(-1, -1)` is the IMM signal
 * "the editor cleared its composing region", and most IMEs react to it
 * defensively by calling `IC.finishComposingText`. That fires
 * `nativeFinishComposingText`, which on the wayland side commits whatever
 * preedit the test just set — racing the next test step. Driving tests
 * through a recording impl removes the system IME from the loop entirely.
 *
 * See also: `notes/text-input.md` and `notes/testing.md` for the failure
 * mode this interface guards against.
 */
interface ImeOutput {
    /** Whether a show request waits for the user's tap ([KeyboardGate]).
     *  Off for recording impls, so tests see every request at once. */
    val waitsForTap: Boolean get() = false

    /** Notify the IME of new selection / composing region. */
    fun updateSelection(view: View, selStart: Int, selEnd: Int, composingStart: Int, composingEnd: Int)

    /** Show the soft keyboard for [view]. */
    fun showSoftInput(view: View)

    /** Hide the soft keyboard attached to [view]. */
    fun hideSoftInput(view: View)

    /** Tell the IME to discard any cached IC and call back into
     *  `View.onCreateInputConnection` for a fresh one. */
    fun restartInput(view: View)
}

/**
 * Production [ImeOutput]. Looks up the system [InputMethodManager] from
 * the view's context at every call (cheap — `getSystemService` is cached
 * per context) and forwards directly. Identical behavior to the original
 * inline calls.
 */
object RealImeOutput : ImeOutput {
    override val waitsForTap: Boolean get() = true

    override fun updateSelection(view: View, selStart: Int, selEnd: Int, composingStart: Int, composingEnd: Int) {
        view.context.getSystemService(InputMethodManager::class.java)
            ?.updateSelection(view, selStart, selEnd, composingStart, composingEnd)
    }

    override fun showSoftInput(view: View) {
        view.context.getSystemService(InputMethodManager::class.java)
            ?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }

    override fun hideSoftInput(view: View) {
        view.context.getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    override fun restartInput(view: View) {
        view.context.getSystemService(InputMethodManager::class.java)
            ?.restartInput(view)
    }
}
