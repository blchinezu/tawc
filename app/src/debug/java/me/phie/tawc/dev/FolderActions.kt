package me.phie.tawc.dev

import me.phie.tawc.folders.FolderStore
import me.phie.tawc.folders.FolderTree
import me.phie.tawc.folders.Folders
import me.phie.tawc.folders.RemoteFolder
import me.phie.tawc.launcher.EntryFields
import me.phie.tawc.launcher.LauncherStore
import me.phie.tawc.terminal.SshRoute
import me.phie.tawc.terminal.SshSecrets
import me.phie.tawc.terminal.SshSlot
import me.phie.tawc.terminal.SshTile
import org.json.JSONArray
import java.util.concurrent.CompletableFuture

/**
 * Remote folders without their screens and without the fingerprint
 * (notes/remote-folders.md). All take `installId`:
 *
 * | Action | Args | Effect |
 * |--------|------|--------|
 * | `folder-tile` | `id`, `command`, optional `entry`, `vpn`, `password`, `entryPassword` | an SSH tile |
 * | `folder-set` | `json`: a list as in `folders.json` | the distro's folders |
 * | `folder-mount` | `folder` | mount, prints what went wrong |
 * | `folder-eject` | `folder`, optional `anyway` | eject, prints the outcome |
 * | `folder-state` | - | a line per folder: id, phase, files not uploaded, failed ones, error |
 */
internal object FolderActions {
    fun registerAll() {
        on("folder-tile") { id, args, _ ->
            val tile = args.getValue("id")
            val route = SshRoute(args.getValue("command"), args["entry"])
            val vpn = args["vpn"]?.let { SshRoute(it) }
            val store = LauncherStore(appContext)
            store.update(id) { e, _ -> e.withShortcut(tile, EntryFields(name = tile.substringAfterLast(':'), exec = route.command, terminal = true, ssh = SshTile(route, vpn))) }
            var secrets = SshSecrets()
            args["password"]?.let { secrets = secrets.with(false, SshSlot.MACHINE, route, it) }
            args["entryPassword"]?.let { secrets = secrets.with(false, SshSlot.ENTRY, route, it) }
            store.passwords(id).set(tile, secrets)
            0
        }
        on("folder-set") { id, args, _ ->
            val a = JSONArray(args.getValue("json"))
            val all = (0 until a.length()).map { RemoteFolder.fromJson(a.getJSONObject(it)) ?: error("bad folder $it") }
            FolderStore(appContext).update(id) { all }
            0
        }
        on("folder-mount") { id, args, _ ->
            val f = FolderStore(appContext).load(id).first { it.id == args["folder"] }
            val done = CompletableFuture<String>()
            Folders.mount(id, f) { done.complete(it ?: "") }
            done.get().let { if (it.isNotEmpty()) out(it) else out("mounted") }
            0
        }
        on("folder-eject") { id, args, _ ->
            val done = CompletableFuture<FolderTree.Ejected>()
            Folders.eject(id, args.getValue("folder"), args["anyway"] == "1") { done.complete(it) }
            out(done.get().name)
            0
        }
        on("folder-state") { id, _, _ ->
            for (f in FolderStore(appContext).load(id)) {
                val s = Folders.stateOf(id, f.id)
                val u = Folders.unsent(id, f.id)
                out("${f.id} ${s.phase} ${u.files} ${u.failed} ${s.error.orEmpty()}")
            }
            0
        }
    }

    private fun on(name: String, run: ActionContext.(id: String, args: Map<String, String>, ctx: ActionContext) -> Int) =
        ActionRegistry.register(name, object : BrokerAction {
            override fun run(args: Map<String, String>, ctx: ActionContext): Int = ctx.run(args.getValue("installId"), args, ctx)
        })
}
