package me.phie.tawc.tasks

/**
 * Walks `/proc` from the app uid (no `su`) and reports every process
 * whose kernel-side `/proc` paths point into a rootfs. The normal
 * task-manager scan classifies paths under `<distros>/<id>/rootfs`
 * first, then maps `<id>` to either a known install or an orphan slot.
 * The cheap `cwd` / `exe` / `root` links nearly always name the rootfs.
 * A tawcroot guest whose `cwd` is outside it (an Android bind such as
 * `/sdcard`) has only its mapped files to tell, since `exe` is tawcroot:
 * those are read from `/proc/<pid>/maps`, which is long for a browser, so
 * only when the links don't answer.
 *
 * Does not see real-`chroot(2)` guests on stock Android — those live
 * under uid 0 and the proc files are masked by hidepid. [SuProcfsScanner]
 * picks them up via `su`.
 *
 * One pass over `/proc`, regardless of how many installs are passed in.
 * The common path extracts the install slot id directly from
 * `<distros>/<id>/rootfs`; scoped rootfs prefixes are only a fallback
 * for callers that intentionally scan one rootfs without orphan data.
 */
internal object AppUidProcfsScanner {

    /**
     * Walk `/proc` and return one [ProcessInfo] per matched pid.
     *
     * @param installs `(rootfsAbsPath, installId)` pairs for every
     *   known slot we want to surface. When [orphanPattern] is present,
     *   paths are first classified under
     *   `rootfsParentPath/<id>/rootfs` and this list supplies the known
     *   install ids. Without [orphanPattern], these paths are the
     *   scoped prefixes to match.
     * @param orphanPattern Optional `(rootfsParentPath, knownIds)` —
     *   processes whose path lives under
     *   `rootfsParentPath/<id>/rootfs` (e.g.
     *   `<appData>/distros/<id>/rootfs`) but whose
     *   extracted slot id isn't in `knownIds` are reported as orphans
     *   (with the slot id preserved on [ProcessInfo.orphanRootfsId]).
     *   Pass `null` to disable orphan detection.
     * @param ownPid Skip this pid in the walk (the calling app's own
     *   pid) so All processes never lists TAWC itself.
     * @param extraCmdlinePath Optional substring; processes whose
     *   `/proc/<pid>/cmdline` contains this are also included. Used
     *   by the install-cancel sweep to catch out-of-rootfs helpers
     *   (`tar`, `find`) running against the install dir from outside.
     *   Tagged with [extraCmdlineId] when matched only by cmdline.
     */
    fun scan(
        installs: List<Pair<String, String>>,
        orphanPattern: OrphanPattern?,
        ownPid: Int,
        extraCmdlinePath: String? = null,
        extraCmdlineId: String? = null,
        proc: ProcFs = RealProcFs,
    ): List<ProcessInfo> =
        walk(installs, orphanPattern, ownPid, extraCmdlinePath, extraCmdlineId, proc).toList()

    /**
     * Which of [installs] run a program, TAWC's services and helpers not
     * counted ([GuestServices.isProgram]): never one that [scan] and
     * [GuestServices.withoutServices] would not name. Stops at the first
     * one of each, so it costs next to nothing while programs run.
     */
    fun busy(
        installs: List<Pair<String, String>>,
        orphanPattern: OrphanPattern,
        ownPid: Int,
        proc: ProcFs = RealProcFs,
    ): Set<String> {
        val busy = HashSet<String>()
        if (installs.isEmpty()) return busy
        for (p in walk(installs, orphanPattern, ownPid, null, null, proc)) {
            val id = p.ownerInstallId ?: continue
            if (id in busy || !GuestServices.isProgram(p) { readParentPid(proc, it) }) continue
            busy += id
            if (busy.size == installs.size) break
        }
        return busy
    }

    /**
     * tawcroot's helpers that hold shared memory and the like
     * (notes/tawcroot/ipc-broker.md). Nothing in `/proc` says whose rootfs
     * they serve, so [scan] doesn't report them.
     */
    fun ipcHelpers(proc: ProcFs = RealProcFs): List<Int> =
        proc.pids().filter { readCmdline(proc, it).startsWith("tawcroot-ipc --ipc-broker") }

    /** [scan], reading each process only when it is asked for. */
    private fun walk(
        installs: List<Pair<String, String>>,
        orphanPattern: OrphanPattern?,
        ownPid: Int,
        extraCmdlinePath: String?,
        extraCmdlineId: String?,
        proc: ProcFs,
    ): Sequence<ProcessInfo> = sequence {
        if (installs.isEmpty() && orphanPattern == null && extraCmdlinePath == null) {
            return@sequence
        }

        // Sort longest-first so the scoped fallback remains robust for
        // hypothetical nested rootfs paths. The normal task-manager path
        // uses orphanPattern.parentPath to classify all rootfs paths
        // under distros/ first, then assigns the extracted slot id to
        // a known install or orphan.
        val sortedInstalls = installs
            .map { (path, id) -> RootfsPrefix(path.trimEnd('/'), id) }
            .sortedByDescending { it.rootfs.length }
        val classifier = RootfsClassifier(
            distrosParent = orphanPattern?.parentPath?.trimEnd('/'),
            knownIds = orphanPattern?.knownIds.orEmpty(),
            scopedInstalls = sortedInstalls,
        )

        for (pid in proc.pids()) {
            if (pid == ownPid) continue

            var matchedInstall: String? = null
            var matchedOrphan: String? = null
            val match = classify(proc, pid, classifier)
            if (match != null) {
                matchedInstall = match.ownerInstallId
                matchedOrphan = match.orphanRootfsId
            }
            // Only read cmdline if we either need it for the result
            // (a path match hit) or for the cmdline substring filter.
            val needCmdline = matchedInstall != null || matchedOrphan != null ||
                extraCmdlinePath != null
            val cmdline = if (needCmdline) readCmdline(proc, pid) else ""
            if (matchedInstall == null && matchedOrphan == null && extraCmdlinePath != null) {
                if (cmdline.contains(extraCmdlinePath)) {
                    matchedInstall = extraCmdlineId
                }
            }
            if (matchedInstall == null && matchedOrphan == null) continue

            val comm = proc.small(pid, "comm")?.trim().orEmpty()
            // tawcroot puts the guest's own command line there before the
            // program runs; until then only its files name it.
            val mapped = if (match != null && (cmdline.isBlank() || isTawcrootExecChild(cmdline))) {
                firstMapsMatch(proc, pid, classifier)?.takeIf { it.sameOwner(match) }?.commandPath ?: match.commandPath
            } else {
                null
            }
            val guestCommand = guestCommand(cmdline, comm, mapped)
            val cwd = guestCwd(proc, pid, classifier)
            yield(ProcessInfo(
                pid = pid,
                parentPid = readParentPid(proc, pid) ?: 0,
                ownerInstallId = matchedInstall,
                orphanRootfsId = matchedOrphan,
                comm = comm,
                cmdline = cmdline,
                cwd = cwd,
                guestCommand = guestCommand,
                displayCommand = binaryName(guestCommand),
                requiresSu = false,
            ))
        }
    }

    private fun readParentPid(proc: ProcFs, pid: Int): Int? {
        val stat = proc.small(pid, "stat") ?: return null
        val afterComm = stat.substringAfterLast(") ", missingDelimiterValue = "")
        return afterComm.trim().split(' ', limit = 3).getOrNull(1)?.toIntOrNull()
    }

    private fun guestCwd(proc: ProcFs, pid: Int, classifier: RootfsClassifier): String {
        val cwd = readlink(proc, pid, "cwd") ?: return ""
        return classifier.match(cwd)?.commandPath ?: cwd
    }

    /** Installed slots beat orphan slots among the links; maps only when
     *  no link is in a rootfs. */
    private fun classify(proc: ProcFs, pid: Int, classifier: RootfsClassifier): RootfsMatch? {
        var orphan: RootfsMatch? = null
        for (name in LINKS) {
            val match = classifier.match(readlink(proc, pid, name) ?: continue) ?: continue
            if (match.ownerInstallId != null) return match
            if (orphan == null) orphan = match
        }
        return orphan ?: firstMapsMatch(proc, pid, classifier)
    }

    // The kernel appends " (deleted)" to the target of an unlinked file
    // that is still open. Strip it so prefix matching still works for
    // orphans whose rootfs has been wiped.
    private fun readlink(proc: ProcFs, pid: Int, name: String): String? =
        proc.link(pid, name)?.removeSuffix(" (deleted)")

    /** `/proc/<pid>/cmdline` is NUL-separated; render as space-separated. */
    private fun readCmdline(proc: ProcFs, pid: Int): String {
        val raw = proc.small(pid, "cmdline") ?: return ""
        return raw.trimEnd('\u0000').replace('\u0000', ' ')
    }

    private fun guestCommand(
        cmdline: String,
        comm: String,
        mappedGuestPath: String?,
    ): String {
        val cleanWrapper = strippedTawcrootCommand(cmdline)
        return when {
            cleanWrapper.isNotBlank() -> cleanWrapper
            isTawcrootExecChild(cmdline) -> mappedGuestPath ?: UNKNOWN_COMMAND
            else -> cmdline.ifBlank { mappedGuestPath ?: comm.ifBlank { UNKNOWN_COMMAND } }
        }
    }

    private fun isTawcrootExecChild(cmdline: String): Boolean {
        val args = cmdline.split(' ').filter { it.isNotEmpty() }
        return args.size >= 3 && isTawcrootArg(args[0]) && args[1] == "--exec-child"
    }

    private fun strippedTawcrootCommand(cmdline: String): String {
        val args = cmdline.split(' ').filter { it.isNotEmpty() }
        val marker = args.indexOf("--")
        if (marker < 0 || marker + 1 >= args.size) return ""
        if (!args.take(marker).any { isTawcrootArg(it) }) return ""
        var start = marker + 1
        if (start + 1 < args.size && args[start].endsWith("/env") && args[start + 1] == "-i") {
            start += 2
            while (start < args.size && ROOTFS_ENV_ASSIGNMENT.matches(args[start])) start++
        }
        if (start >= args.size) return ""
        if (start + 2 < args.size &&
            args[start].endsWith("/bash") &&
            args[start + 1] == "-lc"
        ) {
            return args.drop(start + 2).joinToString(" ")
        }
        return args.drop(start).joinToString(" ")
    }

    private fun isTawcrootArg(arg: String): Boolean =
        arg == "tawcroot" || arg.endsWith("/libtawcroot.so")

    /**
     * The first program (not a library) mapped from a rootfs, else the
     * first library, an installed slot's first.
     */
    private fun firstMapsMatch(proc: ProcFs, pid: Int, classifier: RootfsClassifier): RootfsMatch? = try {
        var installed: RootfsMatch? = null
        var orphan: RootfsMatch? = null
        var program: RootfsMatch? = null
        proc.maps(pid)?.use { maps ->
            executableMappings(maps) { path ->
                val match = classifier.match(path)
                if (match != null) {
                    if (match.ownerInstallId == null) orphan = orphan ?: match else installed = installed ?: match
                    if (isPrimaryExecutablePath(match.commandPath)) program = match
                }
                program != null
            }
        }
        program ?: installed ?: orphan
    } catch (_: Throwable) {
        null
    }

    private fun isPrimaryExecutablePath(path: String?): Boolean {
        if (path.isNullOrBlank()) return false
        val name = path.substringAfterLast('/')
        if (name.startsWith("ld-") || name.startsWith("ld-linux")) return false
        if (name.endsWith(".so") || ".so." in name) return false
        return true
    }

    private fun binaryName(command: String): String {
        if (command == UNKNOWN_COMMAND) return command
        val first = command.trim().split(WHITESPACE, limit = 2).firstOrNull().orEmpty()
        return first.substringAfterLast('/').ifBlank { UNKNOWN_COMMAND }
    }

    private fun stripDeletedSuffix(path: String): String =
        if (path.endsWith(" (deleted)")) path.removeSuffix(" (deleted)") else path

    private fun pathInRootfs(path: String, rootfs: String): Boolean =
        path == rootfs || path.startsWith("$rootfs/")

    private data class RootfsPrefix(val rootfs: String, val id: String)

    private data class RootfsMatch(
        val ownerInstallId: String?,
        val orphanRootfsId: String?,
        val commandPath: String?,
    ) {
        fun sameOwner(other: RootfsMatch) =
            ownerInstallId == other.ownerInstallId && orphanRootfsId == other.orphanRootfsId
    }

    private class RootfsClassifier(
        private val distrosParent: String?,
        private val knownIds: Set<String>,
        private val scopedInstalls: List<RootfsPrefix>,
    ) {
        fun match(rawPath: String): RootfsMatch? {
            val path = stripDeletedSuffix(rawPath)
            matchDistrosSlot(path)?.let { return it }

            for (install in scopedInstalls) {
                if (pathInRootfs(path, install.rootfs)) {
                    return RootfsMatch(
                        ownerInstallId = install.id,
                        orphanRootfsId = null,
                        commandPath = guestPathForRootfsPath(path, install.rootfs),
                    )
                }
            }
            return null
        }

        private fun matchDistrosSlot(path: String): RootfsMatch? {
            val parent = distrosParent ?: return null
            val prefix = "$parent/"
            if (!path.startsWith(prefix)) return null
            val rest = path.substring(prefix.length)
            val slotEnd = rest.indexOf('/')
            if (slotEnd <= 0) return null
            val afterSlot = rest.substring(slotEnd + 1)
            if (afterSlot != "rootfs" && !afterSlot.startsWith("rootfs/")) return null
            val commandPath = when {
                afterSlot == "rootfs" -> "/"
                else -> "/" + afterSlot.removePrefix("rootfs/")
            }
            return rest.substring(0, slotEnd)
                .let { slot ->
                    if (slot in knownIds) {
                        RootfsMatch(
                            ownerInstallId = slot,
                            orphanRootfsId = null,
                            commandPath = commandPath,
                        )
                    } else {
                        RootfsMatch(
                            ownerInstallId = null,
                            orphanRootfsId = slot,
                            commandPath = commandPath,
                        )
                    }
                }
        }

        private fun guestPathForRootfsPath(path: String, rootfs: String): String =
            if (path == rootfs) "/" else "/" + path.removePrefix("$rootfs/")
    }

    /** See [scan]. */
    data class OrphanPattern(val parentPath: String, val knownIds: Set<String>)

    private val LINKS = arrayOf("cwd", "exe", "root")
    private val WHITESPACE = Regex("\\s+")
    private val ROOTFS_ENV_ASSIGNMENT = Regex("[A-Za-z_][A-Za-z0-9_]*=.*")
    private const val UNKNOWN_COMMAND = "unknown command"
}
