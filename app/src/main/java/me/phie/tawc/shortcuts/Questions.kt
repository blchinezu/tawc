package me.phie.tawc.shortcuts

import android.content.Context
import android.util.Log
import me.phie.tawc.Screens
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** What a program's portal call asks the user, for [ProgramKeysActivity]. */
internal object Questions {
    private const val TAG = "tawc"
    /** Android shows no window of an app in the background. */
    private const val SHOW_MS = 5_000L

    sealed class Question<A : Any> {
        abstract val installId: String
        abstract val program: String
        /** For people. */
        abstract val name: String
    }

    /** Which keys for [shortcuts]? */
    class Keys(override val installId: String, override val program: String, override val name: String, val shortcuts: List<Shortcut>) :
        Question<Chosen>()

    /** May it type into other windows? */
    class Typing(override val installId: String, override val program: String, override val name: String) : Question<Boolean>()

    /** May it know where the phone is? [allowed]: it may, and only Android has to be asked (again). */
    class Location(override val installId: String, override val program: String, override val name: String, val allowed: Boolean) :
        Question<Boolean>()

    sealed interface Chosen {
        class Saved(val shortcuts: List<Shortcut>) : Chosen
        data object Cancelled : Chosen
    }

    private class Open(val question: Question<*>, val answer: (Any?) -> Unit) {
        @Volatile var shown = false
    }

    private val ids = AtomicInteger()
    private val open = ConcurrentHashMap<Int, Open>()
    private val executor = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "tawc-questions").apply { isDaemon = true } }

    /** [answer] runs once, on a thread of its own; null: the user couldn't be asked. */
    fun <A : Any> ask(context: Context, question: Question<A>, answer: (A?) -> Unit) {
        val id = ids.incrementAndGet()
        @Suppress("UNCHECKED_CAST")
        open[id] = Open(question) { answer(it as A?) }
        runCatching { Screens.start(context, ProgramKeysActivity.question(context, id)) }.onFailure {
            Log.w(TAG, "shortcuts: no dialog", it)
            answer(id, null)
        }
        executor.schedule({ if (open[id]?.shown == false) answer(id, null) }, SHOW_MS, TimeUnit.MILLISECONDS)
    }

    /** Null: it doesn't stand anymore. */
    fun shown(id: Int): Question<*>? = open[id]?.also { it.shown = true }?.question

    fun answer(id: Int, answer: Any?) {
        val asked = open.remove(id) ?: return
        executor.execute { asked.answer(answer) }
    }
}
