package me.phie.tawc.pages

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.slider.LabelFormatter
import com.google.android.material.slider.Slider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import me.phie.tawc.GraphicsBackend
import me.phie.tawc.GuiScale
import me.phie.tawc.R
import me.phie.tawc.battery.WindowScale
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.launcher.GraphicsChoice
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.launcher.ZinkGpu
import me.phie.tawc.levels.Chain
import me.phie.tawc.levels.Layer
import me.phie.tawc.levels.Level
import me.phie.tawc.levels.Levels
import me.phie.tawc.levels.RunLine
import me.phie.tawc.levels.RunSetting
import me.phie.tawc.levels.TileKind
import me.phie.tawc.lock.DistroLock
import me.phie.tawc.ui.Row
import me.phie.tawc.ui.RowGroup
import me.phie.tawc.ui.Segments
import me.phie.tawc.ui.Sheet
import me.phie.tawc.ui.doorView
import me.phie.tawc.ui.dp
import me.phie.tawc.ui.dpf
import me.phie.tawc.ui.focusRing
import me.phie.tawc.ui.group
import me.phie.tawc.ui.label
import me.phie.tawc.ui.look
import me.phie.tawc.ui.note
import me.phie.tawc.ui.pressable
import me.phie.tawc.ui.radioRow
import me.phie.tawc.ui.row
import me.phie.tawc.ui.shape
import me.phie.tawc.ui.weight

/**
 * One setting about how apps run, at one level, with all levels it comes from
 * (notes/levels.md): tapping one of those shows the same sheet for it. A pick
 * counts at once.
 */
class RunSheet private constructor(private val context: Context, private var level: Level, private val line: RunLine) {
    private val texts = RunTexts(context)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val sheet = Sheet(context, context.getString(line.main.title))
    private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private var part: RunSetting<*> = line.main
    private var chain: Chain? = null
    private var below: List<Layer> = emptyList()
    private var distros: Map<String, Installation> = emptyMap()

    init {
        sheet.add(body)
        sheet.onClosed = { scope.cancel() }
        scope.launch {
            combine(Levels.changed, LauncherStore.writes, WindowScale.changes) { _, _, _ -> }.collectLatest { load() }
        }
    }

    private suspend fun load() {
        val at = level
        val new = Levels.load(context, at) ?: return sheet.close()
        val under = if (at == Level.Everywhere) Levels.below(context, at) { !it.locked || DistroLock.isUnlocked(it.id) } else emptyList()
        distros = kotlinx.coroutines.withContext(Dispatchers.IO) { InstallationStore(context).list().associateBy { it.id } }
        if (at != level) return
        chain = new
        below = under
        show()
        if (!sheet.isShowing) sheet.show()
    }

    private fun goTo(new: Level) {
        level = new
        scope.launch { load() }
    }

    private fun show() {
        val chain = chain ?: return
        body.removeAllViews()
        body.addView(ladder(chain))
        if (line === RunLine.SCALE) scaleParts(chain)
        choices(chain)
        note(chain)?.let { body.addView(context.note(it, sp = 13.5f).apply { setPadding(dp(6), dp(12), dp(6), 0) }) }
        different()
    }

    // ---- the chain ------------------------------------------------------

    private fun ladder(chain: Chain): View {
        // A step that is TAWC's own only where it has a say.
        val steps = chain.layers.filter { it.level != null || part.get(it.choices) != null }
        if (steps.size < 2) return context.note(context.getString(R.string.run_everywhere)).apply { setPadding(dp(4), 0, dp(4), dp(14)) }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(16))
            steps.forEachIndexed { i, layer ->
                val on = LayerChain(chain, layer)
                val set = part.get(layer.choices) != null
                val value = if (set) on.value() else context.getString(R.string.run_ladder_same)
                addView(Step(context, texts.nameOf(layer), value, set, layer === chain.own, first = i == 0, last = i == steps.lastIndex).apply {
                    val to = layer.level
                    if (to != null && layer !== chain.own) setOnClickListener { goTo(to) }
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            }
        }
    }

    /** [chain] as [layer] sees it. */
    private inner class LayerChain(chain: Chain, layer: Layer) {
        private val upTo = Chain(layer.level ?: chain.level, chain.layers.subList(0, chain.layers.indexOf(layer) + 1), chain.kind, chain.isBrowser)
        fun value(): String = texts.value(part, upTo)
    }

    @SuppressLint("ViewConstructor")
    private class Step(
        context: Context, name: String, value: String, private val set: Boolean, here: Boolean, private val first: Boolean, private val last: Boolean,
    ) : LinearLayout(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(42)
            setPadding(dp(36), dp(4), dp(10), dp(4))
            val color = if (here) look.ink else look.muted
            addView(TextView(context).apply {
                text = name
                look(15f, color, if (here) 600 else 400)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(TextView(context).apply {
                text = value
                look(15f, color, if (here) 600 else 400)
                gravity = Gravity.END
            }, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.marginStart = dp(12) })
            setWillNotDraw(false)
        }

        override fun setOnClickListener(l: OnClickListener?) {
            super.setOnClickListener(l)
            background = context.pressable(0, 12f)
            foreground = context.focusRing(12f)
        }

        override fun onDraw(canvas: Canvas) {
            val x = dpf(15f)
            val y = height / 2f
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = dpf(2.5f)
            paint.color = look.line
            if (!first) canvas.drawLine(x, 0f, x, y - dpf(6.5f), paint)
            if (!last) canvas.drawLine(x, y + dpf(6.5f), x, height.toFloat(), paint)
            paint.color = if (set) look.accent else look.muted
            paint.style = if (set) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
            canvas.drawCircle(x, y, dpf(5.2f), paint)
        }
    }

    // ---- what can be picked ---------------------------------------------

    private fun scaleParts(chain: Chain) {
        val words = listOf(R.string.run_scale_screen, R.string.run_scale_desk, R.string.run_scale_monitor).map(context::getString)
        body.addView(Segments(context, words, line.settings.indexOf(part)) {
            part = line.settings[it]
            show()
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).also { it.bottomMargin = context.dp(14) })
        val about = when (part) {
            RunSetting.SCALE -> R.string.run_scale_about_screen
            RunSetting.SCALE_DESK -> R.string.run_scale_about_desk
            else -> R.string.run_scale_about_monitor
        }
        preview = Preview(context).also { p ->
            texts.scaleOf(part, chain)?.let { p.scale = it }
            body.addView(p, LinearLayout.LayoutParams(MATCH_PARENT, context.dp(150)).also { it.bottomMargin = context.dp(10) })
        }
        body.addView(context.note(context.getString(about), sp = 13.5f).apply { setPadding(dp(6), 0, dp(6), dp(12)) })
    }

    private var preview: Preview? = null

    private fun choices(chain: Chain) {
        val everywhere = chain.level == Level.Everywhere
        val own = line.settings.any { (it === part || line !== RunLine.SCALE) && chain.isOwn(it) }
        val rows = ArrayList<Row>()
        if (!everywhere) {
            val from = chain.from(part, above = true)
            rows += context.radioRow(texts.sameAs(from), texts.value(part, chain, above = true), on = !own) {
                rows.forEachIndexed { i, r -> r.checked = i == 0 }
                // Both of a pair, but a size is only one of the three.
                val clear = if (line === RunLine.SCALE) listOf(part) else line.settings
                change(chain) { c -> clear.fold(c) { all, s -> clear(s, all) } }
            }
        }
        val counts = everywhere || own
        val steps = texts.steps(part)
        val group = context.group()
        if (steps != null) {
            if (line === RunLine.SCALE) rows += scaleRules(chain, counts, rows)
            val at = chain.value(part)
            val isRule = line === RunLine.SCALE && (at == GuiScale.AUTOMATIC || at == GuiScale.OFF)
            val shown: Any = if (line === RunLine.SCALE) texts.scaleOf(part, chain) ?: 1f else at
            rows += slider(chain, part, steps, shown, on = counts && !isRule, rows, title = if (everywhere && line !== RunLine.SCALE) null else context.getString(R.string.run_own))
            group.add(*rows.toTypedArray())
        } else {
            val now = texts.optionOf(part, chain)
            for (o in texts.options(part, chain)) {
                rows += context.radioRow(o.name, o.detail, on = counts && now == o.value) {
                    rows.forEach { it.checked = it.title == o.name }
                    pick(chain, part, o.value)
                }
            }
            group.add(*rows.toTypedArray())
        }
        body.addView(group)
        if (line === RunLine.AFTER) {
            // Nothing to wait for without something to do.
            if (texts.optionOf(RunSetting.AFTER, chain) != me.phie.tawc.battery.PowerMode.NORMAL) {
                val minutes = RunSetting.AFTER_MINUTES
                body.addView(context.label(context.getString(R.string.run_after_minutes)))
                body.addView(context.group(slider(chain, minutes, texts.steps(minutes)!!, chain.value(minutes), on = true, emptyList(), title = null)))
            }
        }
    }

    private fun scaleRules(chain: Chain, counts: Boolean, rows: List<Row>): List<Row> {
        val value = part.get(chain.own.choices)
        fun rule(name: Int, detail: Int, choice: Float) = context.radioRow(context.getString(name), context.getString(detail), on = counts && value == choice) {
            rows.forEach { it.checked = it.title == context.getString(name) }
            pick(chain, part, choice)
        }
        return listOfNotNull(
            rule(
                R.string.run_scale_automatic,
                when (part) {
                    RunSetting.SCALE_DESK -> R.string.run_scale_automatic_desk
                    RunSetting.SCALE_MONITOR -> if (texts.scaleOf(part, chain) == null) R.string.run_scale_automatic_monitor else R.string.run_scale_automatic_detail
                    else -> R.string.run_scale_automatic_detail
                },
                GuiScale.AUTOMATIC,
            ),
            if (part === RunSetting.SCALE_DESK) rule(R.string.run_scale_same_desk, R.string.run_scale_same_desk_detail, GuiScale.OFF) else null,
        )
    }

    /** A line with a slider over [steps]; [title] null: it is the only thing there is. */
    private fun slider(chain: Chain, setting: RunSetting<*>, steps: List<Any>, now: Any, on: Boolean, rows: List<Row>, title: String?): Row {
        val row = if (title == null) Row(context) else Row(context, Row.Kind.RADIO)
        fun say(value: Any) {
            row.title = title ?: texts.step(setting, value)
            row.value = if (title == null) null else texts.step(setting, value)
            row.detail = texts.stepDetail(setting, value)
        }
        say(now)
        row.checked = on
        val at = texts.nearest(steps, now)
        val slider = Slider(context).apply {
            valueFrom = 0f
            valueTo = steps.lastIndex.coerceAtLeast(1).toFloat()
            stepSize = 1f
            value = at.toFloat()
            isTickVisible = false
            labelBehavior = LabelFormatter.LABEL_GONE
            contentDescription = context.getString(setting.title)
            setLabelFormatter { texts.step(setting, steps[it.toInt().coerceIn(steps.indices)]) }
        }
        var dragging = false
        fun take() {
            rows.forEach { it.checked = false }
            row.checked = true
            pick(chain, setting, steps[slider.value.toInt()])
        }
        slider.addOnChangeListener { _, value, fromUser ->
            val v = steps[value.toInt()]
            say(v)
            if (setting in RunSetting.SCALES) preview?.scale = v as Float
            // Keys and accessibility services move it without a drag.
            if (fromUser && !dragging) take()
        }
        slider.addOnSliderTouchListener(object : Slider.OnSliderTouchListener {
            override fun onStartTrackingTouch(s: Slider) {
                dragging = true
            }

            override fun onStopTrackingTouch(s: Slider) {
                dragging = false
                take()
            }
        })
        row.below(slider, 0)
        if (title != null) row.click { take() }
        return row
    }

    private fun pick(chain: Chain, setting: RunSetting<*>, value: Any) = change(chain) { set(setting, it, value) }

    private fun <T : Any> set(s: RunSetting<T>, c: me.phie.tawc.levels.Choices, value: Any): me.phie.tawc.levels.Choices {
        @Suppress("UNCHECKED_CAST")
        return s.with(c, value as T)
    }

    private fun <T : Any> clear(s: RunSetting<T>, c: me.phie.tawc.levels.Choices) = s.with(c, null)

    private fun change(chain: Chain, change: (me.phie.tawc.levels.Choices) -> me.phie.tawc.levels.Choices) {
        val app = context.applicationContext
        Levels.change(app, chain.level, chain.kind, { ok -> if (!ok) Toast.makeText(app, R.string.run_failed, Toast.LENGTH_LONG).show() }, change)
    }

    // ---- below ----------------------------------------------------------

    private fun note(chain: Chain): String? = when (part) {
        RunSetting.GRAPHICS -> {
            val zink = chain.value(RunSetting.GRAPHICS) == GraphicsChoice.Backend(GraphicsBackend.LIBHYBRIS_ZINK)
            val distro = chain.level.distro
            val works = !zink || distro == null || ZinkGpu.ready(File(InstallationStore(context).rootfsDir(distro).path))
            if (works) context.getString(R.string.run_graphics_note) else context.getString(R.string.run_graphics_no_mesa)
        }
        RunSetting.AFTER, RunSetting.BACKGROUND -> context.getString(if (chain.kind == TileKind.TERMINAL) R.string.battery_terminal_detail else R.string.battery_left_alone)
        else -> null
    }

    /** Who doesn't do as chosen for everywhere. */
    private fun different() {
        val found = below.filter { part.get(it.choices) != null || line !== RunLine.SCALE && line.isIn(it.choices) }
        if (found.isEmpty()) return
        body.addView(context.label(context.getString(R.string.run_different_label)))
        body.addView(RowGroup(context).add(*found.take(MOST).map { layer ->
            val to = layer.level!!
            val inst = distros[to.distro]
            context.row(layer.name, if (to is Level.Tile && inst != null) context.getString(R.string.run_in_distro, me.phie.tawc.install.distro.DistroRegistry.displayLabel(inst)) else null) { goTo(to) }.apply {
                if (inst != null) leading(context.doorView(inst))
                arrow()
            }
        }.toTypedArray()))
    }

    /** A bit of a program at the chosen size. */
    @SuppressLint("ViewConstructor")
    private class Preview(context: Context) : FrameLayout(context) {
        private val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = context.shape(look.card, 12f, 12f, look.edge)
        }

        var scale = 1f
            set(value) {
                field = value
                build()
            }

        init {
            background = context.shape(look.card2, 20f)
            clipToOutline = true
            setPadding(dp(14), dp(14), 0, 0)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            addView(card, LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
            build()
        }

        /** Real pixels per logical one, as a window of a program has them. */
        private fun px(v: Float) = v * scale

        private fun build() {
            card.removeAllViews()
            card.setPadding(px(14f).toInt(), px(12f).toInt(), px(40f).toInt(), px(14f).toInt())
            fun line(id: Int, size: Float, color: Int, weight: Int) = TextView(context).apply {
                text = context.getString(id)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, px(size))
                setTextColor(color)
                typeface = weight(weight)
                maxLines = 1
            }
            card.addView(line(R.string.run_preview_title, 15f, look.ink, 700))
            card.addView(line(R.string.run_preview_text, 13f, look.muted, 400), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = px(3f).toInt() })
            card.addView(line(R.string.run_preview_button, 13f, look.onAccent, 600).apply {
                background = context.shape(look.accent, scale * 6f / resources.displayMetrics.density)
                setPadding(px(12f).toInt(), px(5f).toInt(), px(12f).toInt(), px(5f).toInt())
            }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).also { it.topMargin = px(9f).toInt() })
        }
    }

    companion object {
        private const val MOST = 8

        fun open(context: Context, level: Level, line: RunLine) {
            RunSheet(context, level, line)
        }
    }
}

/** A row that is a slider over [values]. */
fun <T : Any> sliderRow(context: Context, values: List<T>, now: T, name: (T) -> String, pick: (T) -> Unit): Row {
    val row = Row(context)
    row.title = name(now)
    val slider = Slider(context).apply {
        valueFrom = 0f
        valueTo = values.lastIndex.coerceAtLeast(1).toFloat()
        stepSize = 1f
        value = values.indexOf(now).coerceAtLeast(0).toFloat()
        isTickVisible = false
        labelBehavior = LabelFormatter.LABEL_GONE
        setLabelFormatter { name(values[it.toInt().coerceIn(values.indices)]) }
        addOnChangeListener { _, at, fromUser ->
            row.title = name(values[at.toInt()])
            if (fromUser) pick(values[at.toInt()])
        }
    }
    return row.below(slider, 0)
}
