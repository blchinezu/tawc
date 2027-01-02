package me.phie.tawc.launcher

import me.phie.tawc.levels.Levels
import me.phie.tawc.PointerEmulation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class EntryLauncherTest {

    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun execArgv0() {
        assertEquals("chatgpt", EntryLauncher.execArgv0("chatgpt --foo"))
        assertEquals("/usr/bin/x", EntryLauncher.execArgv0("  /usr/bin/x"))
        assertEquals("/opt/My App/run", EntryLauncher.execArgv0("\"/opt/My App/run\" --a"))
        assertEquals("a\"b", EntryLauncher.execArgv0("\"a\\\"b\""))
        assertNull(EntryLauncher.execArgv0("   "))
        assertNull(EntryLauncher.execArgv0("\"unterminated"))
    }

    /** Runs [guiCommand] for `app` through bash; returns the args `app`
     *  saw, then ` preload=<LD_PRELOAD>` when that is set. */
    private fun argsSeen(
        chromium: Boolean,
        exec: String = "app --x",
        link: String? = null,
        gpu: EntryLauncher.GpuRoute = EntryLauncher.GpuRoute.NONE,
        root: File = tmp.newFolder(),
        name: String = "app",
        version: String = "",
    ): String {
        val out = File(root, "args")
        val real = File(root, "opt/app/app").apply {
            parentFile!!.mkdirs()
            writeText(
                "#!/bin/sh\n[ \"$1\" = --version ] && { echo '$version'; exit; }\necho \"${'$'}{TAWC_T:+${'$'}TAWC_T }$*${'$'}{LD_PRELOAD:+ preload=${'$'}LD_PRELOAD}\" > '${out.path}'\n",
            )
            setExecutable(true)
        }
        if (chromium) File(real.parentFile, "chrome_100_percent.pak").writeText("")
        val bin = File(root, "bin").apply { mkdirs() }
        Files.createSymbolicLink(File(bin, name).toPath(), real.toPath())
        val script = "PATH=${bin.path}:/usr/bin:/bin; " + EntryLauncher.guiCommand(exec, link = link, gpu = gpu)
        val proc = ProcessBuilder("bash", "-c", script).apply {
            environment()["HOME"] = root.path
            environment().remove("XDG_CONFIG_HOME")
        }.start()
        assertEquals(0, proc.waitFor())
        return out.readText().trim()
    }

    @Test
    fun chromiumGetsNoSandbox() = assertEquals("--x --no-sandbox --test-type", argsSeen(chromium = true))

    /** Chromium takes only the last `--enable-features`. */
    @Test
    fun chromiumLocation() {
        val location = EntryLauncher.CHROMIUM_LOCATION
        fun seen(version: String, args: String = "", root: File = tmp.newFolder()) =
            argsSeen(chromium = true, exec = "chromium $args", root = root, name = "chromium", version = version)
        val plain = "--no-sandbox --test-type"
        assertEquals("$plain --enable-features=$location", seen("Chromium 162.0.8255.0 "))
        assertEquals("$plain --enable-features=$location", seen("Google Chrome 1000.1.2.3"))
        assertEquals(plain, seen("Chromium 161.0.8219.4 built on Debian GNU/Linux forky/sid"))
        assertEquals(plain, seen(""))
        // A program that only carries Chromium isn't run to ask it.
        assertEquals("--x $plain", argsSeen(chromium = true, version = "Chromium 162.0.1.2"))

        val own = "--enable-features=Z '--enable-features=A,B<C:d/e'"
        assertEquals("--enable-features=Z --enable-features=A,B<C:d/e $plain --enable-features=A,B<C:d/e,$location", seen("Chromium 162.0.1.2", own))
        val root = tmp.newFolder()
        File(root, ".config").mkdirs()
        File(root, ".config/chromium-flags.conf").writeText("# --enable-features=Off\n--x --enable-features=Mine,Other --y\n")
        assertEquals("$plain --enable-features=Mine,Other,$location", seen("Chromium 162.0.1.2", root = root))
    }

    /** Behind "--" they would be files (Arch's Signal). */
    @Test
    fun chromiumFlagsGoBeforeAClosingDoubleDash() {
        assertEquals("--no-sandbox --test-type --", argsSeen(chromium = true, exec = "app --"))
        assertEquals("--no-sandbox --test-type -- sgnl://x", argsSeen(chromium = true, exec = "app --", link = "sgnl://x"))
        assertEquals("--", argsSeen(chromium = false, exec = "app --"))
    }

    /** A lock of a process that is gone, under a hostname the distro no
     *  longer has, goes; every other lock is Chromium's own business. */
    @Test
    fun staleProfileLocksOfAnotherHostnameGo() {
        fun first(vararg command: String) = ProcessBuilder(*command).start().let { it to it.inputStream.bufferedReader().readLine() }
        val dead = first("sh", "-c", "echo $$").let { (process, pid) -> process.waitFor(); pid }
        val (process, alive) = first("sh", "-c", "echo $$; exec sleep 60")
        val host = first("uname", "-n").second
        val targets = mapOf(
            "chromium" to "old-name-$dead", "BraveSoftware/Brave Browser" to "localhost-$dead",
            "ours" to "$host-$dead", "running" to "old-name-$alive",
        )
        fun left(chromium: Boolean): Set<String> {
            val root = tmp.newFolder()
            val locks = targets.mapValues { (dir, target) ->
                File(root, ".config/$dir").apply { mkdirs() }.toPath().resolve("SingletonLock")
                    .also { Files.createSymbolicLink(it, File(target).toPath()) }
            }
            argsSeen(chromium, root = root)
            return locks.filterValues { Files.isSymbolicLink(it) }.keys
        }
        try {
            assertEquals(setOf("ours", "running"), left(chromium = true))
            assertEquals(targets.keys, left(chromium = false))
        } finally {
            process.destroy()
        }
    }

    @Test
    fun otherAppsUntouched() = assertEquals("--x", argsSeen(chromium = false))

    @Test
    fun zinkOtherAppsUntouched() = assertEquals("--x", argsSeen(chromium = false, gpu = EntryLauncher.GpuRoute.ZINK))

    /** No libhybris X11 Vulkan platform or redirect library on the test
     *  host: Chromium starts as before. */
    @Test
    fun chromiumVulkanNeedsItsGuestPieces() =
        assertEquals("--x --no-sandbox --test-type", argsSeen(chromium = true, gpu = EntryLauncher.GpuRoute.CHROMIUM_VULKAN))

    /** Vulkan picked for a program the probe misses (a shared Electron
     *  behind a script): the route still adds `--no-sandbox`. */
    @Test
    fun chromiumVulkanSkipsTheProbe() =
        assertEquals("--x --no-sandbox --test-type", argsSeen(chromium = false, gpu = EntryLauncher.GpuRoute.CHROMIUM_VULKAN))

    @Test
    fun chromiumVulkanRules() {
        val route = EntryLauncher.GpuRoute.CHROMIUM_VULKAN
        val auto = EntryLauncher.guiCommand("app --x", gpu = route)
        assertEquals(true, auto.contains("export HYBRIS_VULKANPLATFORM=x11 LD_AUDIT=${ChromiumVulkan.GUEST_AUDIT};"))
        // The GTK module comes from RootfsEnv for every program now.
        assertEquals(false, auto.contains("GTK_IM_MODULE"))
        assertEquals(true, auto.contains("${EntryLauncher.CHROMIUM_VULKAN_FLAGS} --ozone-platform=x11 --disable-high-precision-scrolling"))
        assertEquals(true, auto.contains("_tawc_f=Vulkan,VulkanFromANGLE,DefaultANGLEVulkan\${_tawc_f:+,\$_tawc_f}"))
        // Another ozone platform can't present through Vulkan here.
        assertEquals(false, EntryLauncher.guiCommand("app --ozone-platform=wayland", gpu = route).contains("LD_AUDIT"))
        // An Exec's own x11 pick is kept, not repeated.
        val x11 = EntryLauncher.guiCommand("app --ozone-platform=x11", gpu = route)
        assertEquals(true, x11.contains("LD_AUDIT"))
        assertEquals(false, x11.contains("--ozone-platform=x11 --"))
    }

    @Test
    fun zinkX11Platform() {
        assertEquals(true, EntryLauncher.guiCommand("app --x", gpu = EntryLauncher.GpuRoute.ZINK).contains("export HYBRIS_VULKANPLATFORM=x11"))
        assertEquals(false, EntryLauncher.guiCommand("app --x").contains("HYBRIS_VULKANPLATFORM"))
    }

    @Test
    fun x11InputMethodCacheEntry() {
        val rootfs = tmp.newFolder()
        assertEquals(null, X11InputMethod.moduleCache(rootfs))
        // Debian keeps it under the multiarch dir.
        val cache = File(rootfs, "usr/lib/aarch64-linux-gnu/gtk-3.0/3.0.0/immodules.cache")
        cache.parentFile!!.mkdirs()
        cache.writeText("# GTK+ Input Method Modules file\n\"/usr/lib/x/im-xim.so\" \n\"xim\" \"X Input Method\" \"gtk30\" \"/usr/share/locale\" \"ko:ja:th:zh\" \n\n")
        assertEquals(cache, X11InputMethod.moduleCache(rootfs))
        val listed = X11InputMethod.withEntry(cache.readText())!!
        assertEquals(true, listed.startsWith(cache.readText().trimEnd('\n')))
        assertEquals(true, listed.endsWith("\n\"${X11InputMethod.GUEST_MODULE}\" \n\"tawc\" \"TAWC\" \"gtk30\" \"\" \"\" \n"))
        assertEquals(null, X11InputMethod.withEntry(listed))
    }

    @Test
    fun chromiumFamilyInRootfs() {
        val rootfs = tmp.newFolder()
        fun file(path: String, text: String = "") = File(rootfs, path).apply { parentFile!!.mkdirs(); writeText(text) }
        // Debian: /usr/bin/chromium is a script, the pak is in /usr/lib/chromium/.
        file("usr/bin/chromium", "#!/bin/sh\n")
        file("usr/lib/chromium/chrome_100_percent.pak")
        // A symlink to a binary next to its pak, reached through merged /bin.
        file("opt/app/app")
        file("opt/app/chrome_100_percent.pak")
        Files.createSymbolicLink(File(rootfs, "usr/bin/app").toPath(), File("/opt/app/app").toPath())
        Files.createSymbolicLink(File(rootfs, "bin").toPath(), File("usr/bin").toPath())
        file("usr/bin/plain")
        assertEquals(true, ChromiumVulkan.isChromiumFamily(rootfs, "chromium %U"))
        assertEquals(true, ChromiumVulkan.isChromiumFamily(rootfs, "/bin/app --x"))
        assertEquals(false, ChromiumVulkan.isChromiumFamily(rootfs, "plain"))
        assertEquals(false, ChromiumVulkan.isChromiumFamily(rootfs, "missing"))
    }

    /** A link is the last argument, as it is, whatever shell syntax it holds. */
    @Test
    fun linkIsTheLastArgument() {
        val root = tmp.newFolder()
        val link = "https://a.b/it's \"q\" ${'$'}(touch ${root.path}/pwned) `touch ${root.path}/pwned`;&|?x=%20#y"
        assertEquals("--x $link", argsSeen(chromium = false, link = link))
        assertEquals("--x --no-sandbox --test-type $link", argsSeen(chromium = true, link = link))
        val out = File(root, "n")
        val exec = "sh -c 'echo ${'$'}# > ${out.path}' sh"
        assertEquals(0, ProcessBuilder("bash", "-c", EntryLauncher.guiCommand(exec, link = link)).start().waitFor())
        assertEquals("1", out.readText().trim())
        assertEquals(false, File(root, "pwned").exists())
    }

    @Test
    fun activationTokenExported() {
        val root = tmp.newFolder()
        val out = File(root, "env")
        val exec = "sh -c 'echo \"${'$'}XDG_ACTIVATION_TOKEN ${'$'}DESKTOP_STARTUP_ID\" > ${out.path}'"
        val proc = ProcessBuilder("bash", "-c", EntryLauncher.guiCommand(exec, "tok'1")).start()
        assertEquals(0, proc.waitFor())
        assertEquals("tok'1 tok'1", out.readText().trim())
    }

    /** The probe looks past an `env K=V` prefix in a packaged Exec. */
    @Test
    fun chromiumBehindEnvGetsNoSandbox() =
        assertEquals("v --x --no-sandbox --test-type", argsSeen(chromium = true, exec = "env TAWC_T=v app --x"))

    /** Store `env` is exported before Exec, quoted; bad names are skipped. */
    @Test
    fun entryEnvExported() {
        val root = tmp.newFolder()
        val out = File(root, "env")
        val exec = "sh -c 'echo \"${'$'}A|${'$'}B\" > ${out.path}'"
        val vars = mapOf("A" to "x y'z", "B" to "${'$'}HOME", "1BAD" to "q; touch ${root.path}/pwned")
        val proc = ProcessBuilder("bash", "-c", EntryLauncher.guiCommand(exec, null, vars)).start()
        assertEquals(0, proc.waitFor())
        assertEquals("x y'z|${'$'}HOME", out.readText().trim())
        assertEquals(false, File(root, "pwned").exists())
    }

    @Test
    fun graphicsAndPointerComeFromTheEntry() {
        val e = LauncherEntry("x", "x", "", "x", false, "", graphics = "cpu", pointer = "nonsense")
        assertEquals("cpu", EntryLauncher.graphicsFor(e)?.key)
        fun run(e: LauncherEntry) = Levels.forLaunch(null, e, everywhere = null)
        assertNull(run(e).pointer)
        val site = e.copy(web = WebApp("https://a.example"))
        assertEquals(PointerEmulation.NONE, run(site).pointer)
        assertEquals(PointerEmulation.HOVER, run(site.copy(pointer = "hover")).pointer)
        assertNull(EntryLauncher.graphicsFor(e.copy(graphics = null)))
        // Vulkan is a route, not a backend: the Settings driver.
        assertNull(EntryLauncher.graphicsFor(e.copy(graphics = "vulkan")))
        assertNull(run(e).fullscreen)
        assertEquals(StartFullscreen.APP, run(e.copy(fullscreen = "app")).fullscreen)
        assertNull(run(e.copy(fullscreen = "nonsense")).fullscreen)
    }
}
