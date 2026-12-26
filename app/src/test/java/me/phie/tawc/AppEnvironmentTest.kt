package me.phie.tawc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AppEnvironmentTest {
    private val d = File("/data/user/0/me.phie.tawc")
    private val paths = AppPaths(
        dataDir = d, filesDir = File(d, "files"), cacheDir = File(d, "cache"), shareDir = File(d, "share"),
        distrosDir = File(d, "distros"), xwaylandDir = File(d, "files/xwayland"), xkbDir = File(d, "files/xkb"),
    )

    private fun sources() = listOf("src/main" to setOf("kt", "java", "c", "cpp"), "../compositor/src" to setOf("rs"))
        .flatMap { (dir, ext) -> File(dir).walkTopDown().filter { it.extension in ext }.toList() }

    private fun code(f: File) = f.readLines().filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }

    @Test fun xwaylandComesFirstOnPath() {
        assertEquals("$d/files/xwayland/bin:/system/bin", AppEnvironment.variables(paths, "/lib", "/system/bin")["PATH"])
        assertEquals("$d/files/xwayland/bin", AppEnvironment.variables(paths, "/lib", null)["PATH"])
        assertTrue(AppEnvironment.variables(paths, "/lib", null).values.none { it.isEmpty() })
    }

    /** Any later write can abort the app while another thread starts a program. */
    @Test fun nothingElseWritesTheEnvironment() {
        val write = Regex("""\b(set_var|remove_var|setenv|unsetenv|putenv|clearenv)\s*\(""")
        val writers = sources().filter { f -> code(f).any { write.containsMatchIn(it) } }.map { it.name }
        assertEquals(listOf("AppEnvironment.kt"), writers)
    }

    /** What the native side insists on is really set. */
    @Test fun everyNameTheNativeSideReadsIsSet() {
        val read = Regex("""(?:require_env|env::var|env::var_os)\("(TAWC_[A-Z_]+)"\)""")
        val names = sources().filter { it.extension == "rs" }
            .flatMap { f -> code(f).flatMap { line -> read.findAll(line).map { it.groupValues[1] } } }.toSet()
        assertTrue(names.toString(), names.size >= 8)
        assertEquals(emptySet<String>(), names - AppEnvironment.variables(paths, "/lib", null).keys)
    }
}
