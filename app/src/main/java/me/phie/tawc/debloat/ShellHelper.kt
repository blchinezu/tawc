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
 */
object ShellHelper {
    private const val SHELL = "com.android.shell"
    private const val WAIT_S = 90L

    /** `PackageManager.DELETE_SYSTEM_APP`: for this user only, the original stays. */
    private const val DELETE_SYSTEM_APP = 4

    @JvmStatic
    fun main(args: Array<String>) {
        println(ShellWire.reply(0, null))
        System.out.flush()
        while (true) {
            val request = ShellWire.request(readLine() ?: break) ?: continue
            val error = try {
                run(request)
            } catch (t: Throwable) {
                val cause = (t as? java.lang.reflect.InvocationTargetException)?.targetException ?: t
                cause.message ?: cause.javaClass.simpleName
            }
            println(ShellWire.reply(request.id, error))
            System.out.flush()
        }
        // Binder threads would keep the process.
        Runtime.getRuntime().exit(0)
    }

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
            else -> "unknown request"
        }
    }

    private fun command(vararg args: String): String? {
        val p = ProcessBuilder(listOf("cmd", "package") + args).redirectErrorStream(true).start()
        p.outputStream.close()
        val out = p.inputStream.bufferedReader().readText()
        return ShellWire.failure(p.waitFor(), out)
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
