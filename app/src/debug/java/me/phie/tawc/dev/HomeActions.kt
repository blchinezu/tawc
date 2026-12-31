package me.phie.tawc.dev

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import me.phie.tawc.MainActivity
import me.phie.tawc.OpenDistro
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.launcher.EntryLauncher
import me.phie.tawc.launcher.LauncherEntry
import me.phie.tawc.pages.Route
import me.phie.tawc.terminal.Runs
import me.phie.tawc.terminal.TerminalWindows

/**
 * Home screen state for tests, without screenshots
 * (notes/exec-broker.md):
 *
 * | Action | Args | Effect |
 * |--------|------|--------|
 * | `home-page` | `page` ∈ [Route.Kind] in lower case, optional `a`, `b`, `c`, `installId` | opens `installId`'s apps or that page in a live [MainActivity] |
 * | `home-state` | | prints `place:<place> page:<page> runs:<n>`, `none` without a home |
 * | `terminal-open` | `installId`, `entryId`, optional `new` | opens a tile that runs in a terminal as a tap does, or with `new=true` as New window does |
 * | `terminal-windows` | optional `installId` | prints a line per terminal window: `<id> <entry id> pid:<pid> visible:<true\|false>` |
 */
internal object HomeActions {
    fun registerAll() {
        ActionRegistry.register("home-page", HomePageAction)
        ActionRegistry.register("home-state", HomeStateAction)
        ActionRegistry.register("terminal-open", TerminalOpenAction)
        ActionRegistry.register("terminal-windows", TerminalWindowsAction)
    }

    private object TerminalOpenAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            val inst = args["installId"]?.takeIf(Installation::isValidId)?.let { InstallationStore(ctx.appContext).load(it) }
            val entryId = args["entryId"]
            if (inst == null || entryId == null) {
                ctx.err("terminal-open: --arg installId=<id> --arg entryId=<id>")
                return 2
            }
            val entry = LauncherEntry.Builtin.fromId(entryId)?.let { LauncherEntry.builtinIn(ctx.appContext, inst, it) }
                ?: LauncherEntry.find(ctx.appContext, inst, entryId)
            if (entry?.terminal != true) {
                ctx.err("terminal-open: '$entryId' is no terminal entry")
                return 1
            }
            val latch = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                try { EntryLauncher.launch(ctx.appContext, inst, entry, newWindow = args["new"] == "true") } finally { latch.countDown() }
            }
            if (latch.await(5, TimeUnit.SECONDS)) return 0
            ctx.err("terminal-open: main loop did not run within 5s")
            return 1
        }
    }

    private object TerminalWindowsAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            for (w in TerminalWindows.all()) {
                if (args["installId"].let { it != null && it != w.installId }) continue
                ctx.out("${w.id} ${w.entryId} pid:${w.pid} visible:${w.visible}")
            }
            return 0
        }
    }

    private fun liveMain(): MainActivity? =
        DevActivityTracker.liveActivities()
            .filterIsInstance<MainActivity>()
            .lastOrNull { !it.isFinishing && !it.isDestroyed }

    /** Puts a live home on [route], with the apps of [installId]. Main thread. */
    fun show(route: Route, installId: String?) {
        if (installId != null) OpenDistro.set(installId)
        liveMain()?.showForDev(route)
    }

    private object HomePageAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            val kind = Route.Kind.entries.firstOrNull { it.name.equals(args["page"], ignoreCase = true) } ?: run {
                ctx.err("home-page: no page '${args["page"]}'")
                return 2
            }
            val installId = args["installId"]?.takeIf { it.isNotBlank() }
            if (installId != null && !Installation.isValidId(installId)) {
                ctx.err("home-page: invalid installId '$installId'")
                return 2
            }
            // `am start` returns before onCreate; give a just-started
            // MainActivity a moment to register.
            val deadline = SystemClock.uptimeMillis() + 3_000
            while (SystemClock.uptimeMillis() < deadline &&
                DevActivityTracker.liveActivities().none { it is MainActivity }
            ) {
                Thread.sleep(50)
            }
            val latch = CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                try {
                    show(Route(kind, args["a"].orEmpty(), args["b"].orEmpty(), args["c"].orEmpty()), installId)
                } finally {
                    latch.countDown()
                }
            }
            if (latch.await(5, TimeUnit.SECONDS)) return 0
            ctx.err("home-page: main loop did not run within 5s")
            return 1
        }
    }

    private object HomeStateAction : BrokerAction {
        override fun run(args: Map<String, String>, ctx: ActionContext): Int {
            val latch = CountDownLatch(1)
            var state = "none"
            Handler(Looper.getMainLooper()).post {
                try {
                    liveMain()?.stateForDev()?.let { (place, page) ->
                        state = "place:$place page:${page.kind} runs:${Runs.all.value.size}".lowercase()
                    }
                } finally {
                    latch.countDown()
                }
            }
            if (!latch.await(5, TimeUnit.SECONDS)) {
                ctx.err("home-state: main loop did not run within 5s")
                return 1
            }
            ctx.out(state)
            return 0
        }
    }
}
