package me.phie.tawc.debloat

import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.content.pm.VersionedPackage
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import java.io.File
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The part that runs outside TAWC, as adb's `shell` user, started from
 * TAWC's APK with `app_process` (assets/apps/android-debloater/link.sh).
 * It reads one request per line and answers each ([ShellWire]).
 *
 * Uninstalling goes to Android's package installer directly: from Android
 * 17 the `pm uninstall` command refuses the device's own apps to everyone
 * but root, while the installer still takes it from the shell user. The
 * others are the commands anyone would type.
 *
 * It outlives the connection for as long as what it is at takes: updating
 * TAWC ends TAWC (link.sh, "trap").
 */
object ShellHelper {
    private const val SHELL = "com.android.shell"
    private const val WAIT_S = 90L

    /** `PackageManager.DELETE_SYSTEM_APP`: for this user only, the original stays. */
    private const val DELETE_SYSTEM_APP = 4

    /** Whether Google's check also looks at what adb installs; unset means yes. */
    private const val CHECK = "verifier_verify_adb_installs"

    /** What [CHECK] was, while it is off. */
    private var checkWas: String? = null

    /** The install being put together. */
    private var session: String? = null

    private val input: InputStream = System.`in`

    @JvmStatic
    fun main(args: Array<String>) {
        println(ShellWire.reply(0, null))
        System.out.flush()
        while (true) {
            val request = ShellWire.request(ShellWire.line(input) ?: break) ?: continue
            value = ""
            val error = try {
                run(request)
            } catch (t: Throwable) {
                val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                cause.message ?: cause.javaClass.simpleName
            }
            println(ShellWire.reply(request.id, error, value))
            System.out.flush()
        }
        runCatching { session?.let { command("install-abandon", it) } }
        runCatching { checkBack() }
        // Binder threads would keep the process.
        Runtime.getRuntime().exit(0)
    }

    /** What the request asked for, if anything. */
    private var value = ""

    /** Null when it worked, else Android's reason. */
    private fun run(r: ShellWire.Request): String? {
        val user = r.user.toString()
        return when (r.verb) {
            "uninstall" -> uninstall(r.target, r.user, 0)
            "uninstall-system" -> uninstall(r.target, r.user, DELETE_SYSTEM_APP)
            "disable" -> command("disable-user", "--user", user, r.target)
            "enable" -> command("enable", "--user", user, r.target)
            "restore" -> command("install-existing", "--user", user, r.target)
            // So that TAWC can switch wireless debugging itself from now on.
            "grant" -> command("grant", "--user", user, r.target, android.Manifest.permission.WRITE_SECURE_SETTINGS)
            "front" -> front(r.target.toInt())
            "unpair" -> unpair(r.target)
            "check-off" -> checkOff()
            "check-back" -> checkBack(r.target)
            "create" -> create(user, r.target)
            "write" -> write(r.target)
            "commit" -> commit(r.target)
            "commit-self" -> commitSelf(user, r.target)
            "obb" -> obb(user, r.target)
            else -> "unknown request"
        }
    }

    private fun command(vararg args: String): String? = output("package", *args).let { (exit, out) -> ShellWire.failure(exit, out) }

    private fun output(vararg args: String): Pair<Int, String> {
        val p = ProcessBuilder(listOf("cmd") + args).redirectErrorStream(true).start()
        p.outputStream.close()
        val out = p.inputStream.bufferedReader().readText()
        return p.waitFor() to out
    }

    // --- Installing (notes/apk-install.md) ---

    private fun checkOff(): String? {
        val was = output("settings", "get", "global", CHECK).second.trim()
        value = was
        if (was == "0") return null
        checkWas = was
        val (exit, out) = output("settings", "put", "global", CHECK, "0")
        return ShellWire.failure(exit, out)
    }

    private fun checkBack(to: String? = checkWas): String? {
        checkWas = null
        val (exit, out) = when (to) {
            null, "0" -> return null
            "null" -> output("settings", "delete", "global", CHECK)
            else -> output("settings", "put", "global", CHECK, to)
        }
        return ShellWire.failure(exit, out)
    }

    /** [size]: of all parts together. */
    private fun create(user: String, size: String): String? {
        val (exit, out) = output("package", "install-create", "-r", "-t", "--user", user, "-S", size)
        // One that failed before.
        session?.let { command("install-abandon", it) }
        session = ShellWire.session(out)
        value = session ?: return ShellWire.failure(exit, out) ?: out
        return null
    }

    /** [target]: session, size and name; the bytes follow. */
    private fun write(target: String): String? {
        val (session, size, name) = target.split(':')
        val p = ProcessBuilder("cmd", "package", "install-write", "-S", size, session, name, "-").redirectErrorStream(true).start()
        val whole = ShellWire.pass(input, size.toLong(), p.outputStream)
        runCatching { p.outputStream.close() }
        if (!whole) {
            // TAWC gave up, or is gone.
            p.destroyForcibly()
            return "cancelled"
        }
        val out = p.inputStream.bufferedReader().readText()
        return ShellWire.failure(p.waitFor(), out)
    }

    private fun commit(id: String): String? {
        session = null
        return command("install-commit", id)
    }

    /** TAWC itself, which ends with it: it is opened again. [target]: session and package. */
    private fun commitSelf(user: String, target: String): String? {
        val (session, pkg) = target.split(':')
        commit(session)?.let { return it }
        runCatching { checkBack() }
        val open = output(
            "activity", "start-activity", "--user", user, "-a", "android.intent.action.MAIN",
            "-c", "android.intent.category.LAUNCHER", "-n", "$pkg/me.phie.tawc.MainActivity",
        )
        return ShellWire.failure(open.first, open.second)
    }

    /** A game's extra files. [target]: package, size and name; the bytes follow. */
    private fun obb(user: String, target: String): String? {
        val (pkg, size, name) = target.split(':')
        val dir = File("/storage/emulated/$user/Android/obb/$pkg")
        val file = File(dir, name)
        dir.mkdirs()
        val out = runCatching { file.outputStream() }
        val whole = ShellWire.pass(input, size.toLong(), out.getOrNull())
        out.getOrNull()?.close()
        out.exceptionOrNull()?.let { throw it }
        if (whole && file.length() == size.toLong()) return null
        file.delete()
        return if (whole) "not all of it could be written" else "cancelled"
    }

    private fun service(name: String): IBinder = Class.forName("android.os.ServiceManager")
        .getMethod("getService", String::class.java).invoke(null, name) as IBinder

    private fun stub(type: String, binder: IBinder): Any =
        Class.forName("$type\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, binder)!!

    private fun uninstall(pkg: String, user: Int, flags: Int): String? {
        val packages = stub("android.content.pm.IPackageManager", service("package"))
        val installer = Class.forName("android.content.pm.IPackageManager").getMethod("getPackageInstaller").invoke(packages)
        val answer = Answer()
        val sender = IntentSender::class.java.getConstructor(IBinder::class.java).newInstance(answer)
        Class.forName("android.content.pm.IPackageInstaller").getMethod(
            "uninstall", VersionedPackage::class.java, String::class.java, Int::class.javaPrimitiveType,
            IntentSender::class.java, Int::class.javaPrimitiveType,
        ).invoke(installer, VersionedPackage(pkg, PackageManager.VERSION_CODE_HIGHEST), SHELL, flags, sender, user)
        return answer.await()
    }

    /** Takes TAWC's own key out of Android's list; the connection ends with it. */
    private fun unpair(fingerprint: String): String? {
        val adb = stub("android.debug.IAdbManager", service("adb"))
        Class.forName("android.debug.IAdbManager").getMethod("unpairDevice", String::class.java).invoke(adb, fingerprint)
        return null
    }

    /** The task TAWC paired from: Android lets no app in the background come forward itself. */
    private fun front(task: Int): String? {
        val am = stub("android.app.IActivityManager", service("activity"))
        Class.forName("android.app.IActivityManager").getMethod(
            "moveTaskToFront", Class.forName("android.app.IApplicationThread"), String::class.java,
            Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, Bundle::class.java,
        ).invoke(am, null, SHELL, task, 0, null)
        // The code may have been typed in the open shade.
        ProcessBuilder("cmd", "statusbar", "collapse").start().waitFor()
        return null
    }

    /** An `IIntentSender` that takes the installer's answer. */
    private class Answer : Binder() {
        private val done = CountDownLatch(1)
        private var status = PackageInstaller.STATUS_FAILURE
        private var message: String? = null

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags)
            data.enforceInterface("android.content.IIntentSender")
            data.readInt()
            val intent = if (data.readInt() != 0) Intent.CREATOR.createFromParcel(data) else null
            status = intent?.getIntExtra(PackageInstaller.EXTRA_STATUS, status) ?: status
            message = intent?.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
            done.countDown()
            return true
        }

        fun await(): String? = when {
            !done.await(WAIT_S, TimeUnit.SECONDS) -> "no answer from Android"
            status == PackageInstaller.STATUS_SUCCESS -> null
            status == PackageInstaller.STATUS_PENDING_USER_ACTION -> "Android wants to ask you first"
            else -> message ?: "status $status"
        }
    }
}
