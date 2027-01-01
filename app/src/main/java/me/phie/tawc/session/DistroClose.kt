package me.phie.tawc.session

import android.content.Context
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import me.phie.tawc.R
import me.phie.tawc.audio.AudioStack
import me.phie.tawc.compositor.NativeBridge
import me.phie.tawc.folders.Folders
import me.phie.tawc.install.ChrootMethod
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.launcher.LaunchRegistry
import me.phie.tawc.notify.SessionBus
import me.phie.tawc.remote.RemoteSession
import me.phie.tawc.syncthing.Syncthing
import me.phie.tawc.tasks.GuestServices
import me.phie.tawc.tasks.ProcessInfo
import me.phie.tawc.tasks.ProcessScanner
import me.phie.tawc.terminal.TerminalSessions
import me.phie.tawc.terminal.TerminalWindows
import java.util.concurrent.TimeUnit

/**
 * Exit for one distro (notes/session-service.md "Closing one distro"):
 * the others go on. Everything here blocks; not on the main thread.
 */
internal object DistroClose {
    private const val TAG = "tawc"
    /** Programs get this long to end when asked to. */
    private const val GRACE_MS = 5_000L
    private const val LOOK_MS = 250L
    /** For uploads, before an update of TAWC goes on. */
    private const val ANDROID_WAITS_MS = 5_000L

    private val state = MutableStateFlow<Set<String>>(emptySet())
    /** Distros being closed now, for their notifications. */
    val closing: StateFlow<Set<String>> = state.asStateFlow()

    /**
     * What runs in [inst] that is the user's, by name, for the question
     * before [close]. Empty: at most TAWC's own helpers do.
     */
    fun running(context: Context, inst: Installation): List<String> {
        val programs = GuestServices.withoutServices(processes(context, inst))
        val pids = programs.mapTo(HashSet()) { it.pid }
        val names = LinkedHashSet<String>()
        val named = HashSet<Int>()
        for (w in NativeBridge.openWindows()) {
            if (w.pid !in pids && w.installId != inst.id) continue
            named += w.pid
            val name = w.desktopName.ifEmpty { w.title }.ifEmpty { w.appId }
            if (name.isNotEmpty()) names += name
        }
        val terminals = TerminalSessions.list(inst.id).filter { it.isRunning && it.pid > 0 }
        if (terminals.isNotEmpty()) {
            names += context.resources.getQuantityString(R.plurals.close_distro_terminals, terminals.size, terminals.size)
            terminals.mapTo(named) { it.pid }
        }
        // One of TAWC's services, but the user's own thing.
        if (Syncthing.isRunning(inst.id)) names += context.getString(R.string.builtin_syncthing)
        if (RemoteSession.state.value.let { it.running && it.distroId == inst.id }) {
            names += context.getString(R.string.title_remote_access)
        }
        names += GuestServices.namesOf(programs, named)
        return names.toList()
    }

    /**
     * End everything in [inst], TAWC's helpers too: ask first, force after
     * [GRACE_MS]. True when nothing is left. To keep anything from starting
     * meanwhile, mark it [me.phie.tawc.install.DistroBusy].
     */
    fun close(context: Context, inst: Installation): Boolean {
        state.update { it + inst.id }
        try {
            return closeNow(context, inst)
        } finally {
            state.update { it - inst.id }
            SessionService.rescanStrays()
        }
    }

    private fun closeNow(context: Context, inst: Installation): Boolean {
        val rootfs = InstallationStore(context).rootfsDir(inst.id).absolutePath
        if (RemoteSession.state.value.distroId == inst.id) RemoteSession.stopNow()
        askToEnd(context, inst)
        await(context, listOf(inst))
        // What they saved there is still on its way.
        Folders.close(inst.id)
        // Last, and by their owners, which would start them again.
        val hadAudio = AudioStack.stopFor(rootfs)
        runCatching { SessionBus.forget(inst.id)?.get(GRACE_MS, TimeUnit.MILLISECONDS) }
        ProcessScanner.killAllInRootfs(
            rootfsPath = rootfs,
            installId = inst.id,
            includeChroot = inst.method == ChrootMethod.KEY,
            log = {},
        )
        // One audio stack serves all distros, from the one that started it.
        if (hadAudio) inUse().firstOrNull { it != inst.id }?.let(AudioStack::ensureForInstall)
        val left = processes(context, inst)
        Log.i(TAG, "closed ${inst.id}" + if (left.isEmpty()) "" else ", but ${left.map { it.displayCommand }} stayed")
        return left.isEmpty()
    }

    /**
     * Android is about to end TAWC with everything in it: programs get the
     * time to save what they have. TAWC's helpers stay.
     */
    fun endPrograms(context: Context, installs: List<Installation>) {
        for (inst in installs) askToEnd(context, inst)
        await(context, installs)
        Folders.close(null, ANDROID_WAITS_MS)
    }

    private fun askToEnd(context: Context, inst: Installation) {
        LaunchRegistry.ending(inst.id)
        // A shell ignores SIGTERM; its tab closes the normal way. An SSH
        // connection's window would stay to make it again.
        TerminalWindows.closeAll(context, inst.id)
        TerminalSessions.hangUp(TerminalSessions.list(inst.id))
        for (p in programs(context, inst)) {
            signal(p, OsConstants.SIGTERM)
            // A paused one (battery/AppPower.kt) gets it only once it goes on.
            signal(p, OsConstants.SIGCONT)
        }
        Syncthing.stopForTeardown(inst.id)
    }

    private fun await(context: Context, installs: List<Installation>) {
        val until = System.currentTimeMillis() + GRACE_MS
        while (System.currentTimeMillis() < until && installs.any { programs(context, it).isNotEmpty() }) Thread.sleep(LOOK_MS)
    }

    /** Whether nothing at all runs in [inst], TAWC's helpers included. */
    fun isClosed(context: Context, inst: Installation): Boolean = processes(context, inst).isEmpty()

    /** Distros with a terminal, a window or a program TAWC started. */
    fun inUse(): Set<String> = SessionSummary.of(SessionHolds.reasons.value)
        .filterValues { it.terminals > 0 || it.windows > 0 || it.commands.isNotEmpty() }.keys - SessionSummary.OWN

    private fun programs(context: Context, inst: Installation) =
        GuestServices.withoutServices(processes(context, inst))

    private fun processes(context: Context, inst: Installation): List<ProcessInfo> =
        ProcessScanner.scan(context, listOf(inst)).processes.filter { it.ownerInstallId == inst.id }

    private fun signal(p: ProcessInfo, signal: Int) {
        // Root's (chroot, debug builds) are left to killAllInRootfs.
        runCatching { Os.kill(p.pid, signal) }
    }
}
