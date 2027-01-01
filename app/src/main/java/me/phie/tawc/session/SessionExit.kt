package me.phie.tawc.session

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants
import android.util.Log
import me.phie.tawc.audio.AudioStack
import me.phie.tawc.compositor.CompositorService
import me.phie.tawc.folders.Folders
import me.phie.tawc.install.ChrootMethod
import me.phie.tawc.install.DistroBusy
import me.phie.tawc.install.Installation
import me.phie.tawc.install.InstallationStore
import me.phie.tawc.launcher.LaunchRegistry
import me.phie.tawc.ops.OperationsRegistry
import me.phie.tawc.remote.RemoteSession
import me.phie.tawc.syncthing.Syncthing
import me.phie.tawc.tasks.AppUidProcfsScanner
import me.phie.tawc.tasks.ProcessScanner
import me.phie.tawc.terminal.TerminalSessions
import me.phie.tawc.terminal.TerminalWindows
import me.phie.tawc.terminal.kill
import me.phie.tawc.zerotier.ZeroTier
import kotlin.concurrent.thread

/**
 * A notification's "Exit". Holds are not released here: each follows its
 * own process/session/compositor down, and [SessionService] stops once the
 * last one is gone.
 */
internal object SessionExit {
    private const val TAG = "tawc"

    /**
     * Close [distroId] and leave the others alone. The last one also takes
     * what they share: display server, networks, helpers. Main thread.
     */
    fun exit(context: Context, distroId: String) {
        val app = context.applicationContext
        val why = app.getString(me.phie.tawc.R.string.zt_why_exit)
        if (distroId == SessionSummary.OWN) {
            if (othersRunning(distroId).isNotEmpty()) return ZeroTier.disconnectUnlinked(why)
            if (!Folders.isAnyMounted) return killEverything(app)
            // Still over the networks that go next.
            thread(name = "tawc-folders-exit", isDaemon = true) {
                Folders.close(null)
                Handler(Looper.getMainLooper()).post { killEverything(app) }
            }
            return
        }
        // Being closed or exported already.
        if (!DistroBusy.mark(distroId, DistroBusy.EXIT)) return
        Log.i(TAG, "Exit of $distroId requested")
        me.phie.tawc.sync.SyncEngine.onExit(distroId)
        SessionWake.set(distroId, false)
        thread(name = "tawc-distro-exit", isDaemon = true) {
            try {
                val inst = InstallationStore(app).load(distroId)
                // An installer's processes are not ours to kill.
                if (inst?.state == Installation.State.READY && !hasLiveInstallOp(distroId)) DistroClose.close(app, inst)
            } catch (t: Throwable) {
                Log.w(TAG, "exit of $distroId failed", t)
            }
            Handler(Looper.getMainLooper()).post {
                val others = othersRunning(distroId)
                if (others.isEmpty()) killEverything(app) else ZeroTier.disconnectFor(distroId, others, why)
                DistroBusy.clear(distroId)
            }
        }
    }

    /** Distros with a notification, or a Syncthing, besides [distroId]. */
    private fun othersRunning(distroId: String): Set<String> =
        SessionService.shownDistros() + Syncthing.runningIds() - distroId

    /**
     * Everything in every rootfs. Main thread. Not for one distro's Exit
     * while others run.
     */
    fun killEverything(context: Context) {
        Log.i(TAG, "Session exit requested")
        me.phie.tawc.sync.SyncEngine.onExit()
        LaunchRegistry.ending(null)
        // Shells die through the normal path: the exit closes the tab
        // (or the detached client drops the entry) and releases the hold.
        for (session in TerminalSessions.all()) session.kill()
        TerminalWindows.closeAll(context.applicationContext)
        RemoteSession.stop()
        ZeroTier.disconnectAll(context.getString(me.phie.tawc.R.string.zt_why_exit))
        CompositorService.stop()
        AudioStack.stopAll()
        me.phie.tawc.notify.SessionBus.stopAll()
        val app = context.applicationContext
        // Rescans stop once anything new takes a hold: whatever the user
        // starts right after Exit must not be caught by a later pass.
        val acquisitions = SessionHolds.acquisitions
        thread(name = "tawc-session-exit", isDaemon = true) {
            val store = InstallationStore(app)
            for (install in store.list()) {
                // An installer's processes are not ours to kill.
                if (install.state != Installation.State.READY || hasLiveInstallOp(install.id)) continue
                try {
                    ProcessScanner.killAllInRootfs(
                        rootfsPath = store.rootfsDir(install.id).absolutePath,
                        installId = install.id,
                        includeChroot = install.method == ChrootMethod.KEY,
                        keepGoing = { SessionHolds.acquisitions == acquisitions },
                        log = {},
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "exit: kill in ${install.id} failed", t)
                }
            }
            stopIpcHelpers { SessionHolds.acquisitions == acquisitions }
            SessionService.rescanStrays()
        }
    }

    /**
     * What programs left in shared memory lives on in tawcroot's helpers.
     * An installation may be using one, and nothing says which.
     */
    private fun stopIpcHelpers(keepGoing: () -> Boolean) {
        if (OperationsRegistry.ops.value.isNotEmpty()) return
        for (pid in AppUidProcfsScanner.ipcHelpers()) {
            if (!keepGoing()) return
            runCatching { Os.kill(pid, OsConstants.SIGKILL) }
        }
    }

    private fun hasLiveInstallOp(id: String): Boolean =
        OperationsRegistry.get("install:$id") != null ||
            OperationsRegistry.get("import:$id") != null ||
            OperationsRegistry.get("uninstall:$id") != null
}
