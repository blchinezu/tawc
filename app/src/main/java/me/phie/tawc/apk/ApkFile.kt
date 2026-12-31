package me.phie.tawc.apk

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

/** What of a bundle fits: see [ApkFile]. */
internal class DeviceTraits(
    /** Best first, as Android names them ("arm64-v8a"). */
    val abis: List<String>,
    val densityDpi: Int,
    /** "en", "pt"... */
    val languages: Set<String>,
)

/**
 * An app as a file: an APK, or one of the archives stores hand out instead
 * (`.xapk`, `.apks`, `.apkm`), which hold the app in parts, one for each
 * processor, screen and language. [parts] are those this device needs, the
 * base first. The names of files say nothing: the parts tell themselves
 * ([ManifestHead]).
 */
internal class ApkFile private constructor(
    private val zip: ZipFile,
    val parts: List<Part>,
    /** Extra files of large games, for `Android/obb`. */
    val obb: List<Part>,
    /** The base itself, when the file is an APK. */
    private val whole: File?,
) : Closeable {
    class Part(val name: String, val size: Long, val open: () -> InputStream)

    /** Not an app, or one TAWC can't read. */
    class NotAnApp : IOException()

    /** All its parts are for other processors. */
    class OtherProcessor(val has: List<String>) : IOException()

    /** The base as a file of its own, in [dir] if it has to be taken out. */
    fun base(dir: File): File {
        if (whole != null) return whole
        val out = File(dir, "base.apk")
        parts.first().open().use { from -> out.outputStream().use(from::copyTo) }
        return out
    }

    override fun close() = zip.close()

    /** One APK in a bundle. */
    internal class Split(val head: ManifestHead, val part: Part, val path: String)

    companion object {
        private const val MANIFEST = "AndroidManifest.xml"
        private const val CONFIG = "config."
        private const val MANIFEST_MAX = 16 shl 20

        /** What the other end takes as a name. */
        private val PLAIN = Regex("[A-Za-z0-9_.]*[A-Za-z0-9_][A-Za-z0-9_.]*")

        private val DENSITIES = mapOf(
            "ldpi" to 120, "mdpi" to 160, "tvdpi" to 213, "hdpi" to 240, "xhdpi" to 320, "xxhdpi" to 480, "xxxhdpi" to 640,
        )
        private val ABIS = listOf("arm64-v8a", "armeabi-v7a", "armeabi", "x86_64", "x86", "riscv64", "mips64", "mips").associateBy { it.replace('-', '_') }
        private val LANGUAGE = Regex("[a-z]{2,3}")

        fun open(file: File, device: DeviceTraits): ApkFile {
            val zip = try {
                ZipFile(file)
            } catch (_: IOException) {
                throw NotAnApp()
            }
            try {
                if (zip.getEntry(MANIFEST) != null) return ApkFile(zip, listOf(Part("base.apk", file.length()) { file.inputStream() }), emptyList(), file)
                val all = zip.entries().asSequence().filter { !it.isDirectory }.toList()
                val splits = all.filter { it.name.endsWith(".apk", ignoreCase = true) }.sortedBy { it.name }.mapNotNull { split(zip, it) }
                val parts = choose(splits, device).mapIndexed { i, s -> Part(if (i == 0) "base.apk" else "$i.apk", s.part.size, s.part.open) }
                val pkg = splits.first { it.head.split == null }.head.pkg
                val obb = all.filter { it.name.substringBeforeLast('/').endsWith("Android/obb/$pkg") }
                    .mapNotNull { e -> e.name.substringAfterLast('/').takeIf(PLAIN::matches)?.let { Part(it, e.size) { zip.getInputStream(e) } } }
                return ApkFile(zip, parts, obb, null)
            } catch (t: Throwable) {
                zip.close()
                throw t
            }
        }

        private fun split(zip: ZipFile, e: ZipEntry): Split? {
            val bytes = try {
                ZipInputStream(zip.getInputStream(e)).use { inner ->
                    generateSequence { inner.nextEntry }.firstOrNull { it.name == MANIFEST }?.let { inner.readAtMost(MANIFEST_MAX) }
                }
            } catch (_: ZipException) {
                // Some can't be read from front to back.
                val out = File(zip.name + ".part")
                try {
                    zip.getInputStream(e).use { from -> out.outputStream().use(from::copyTo) }
                    ZipFile(out).use { inner -> inner.getEntry(MANIFEST)?.let { inner.getInputStream(it).readAtMost(MANIFEST_MAX) } }
                } finally {
                    out.delete()
                }
            } ?: return null
            return Split(ManifestHead.read(bytes) ?: return null, Part(e.name, e.size) { zip.getInputStream(e) }, e.name)
        }

        private fun InputStream.readAtMost(max: Int): ByteArray? {
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val n = read(buffer)
                if (n < 0) return out.toByteArray()
                out.write(buffer, 0, n)
                if (out.size() > max) return null
            }
        }

        /** Those of [splits] that [device] needs, the base first. */
        fun choose(splits: List<Split>, device: DeviceTraits): List<Split> {
            // Google's own tool puts one of everything in a file, for each
            // range of Android versions; the plain name is the one for all.
            val base = splits.filter { it.head.split == null }.minByOrNull { it.path.length } ?: throw NotAnApp()
            val own = splits.filter { it.head.split != null && it.head.pkg == base.head.pkg }
                .groupBy { it.head.split }.values.map { same -> same.minBy { it.path.length } }
            fun kind(s: Split) = s.head.split!!.let { if (CONFIG in it) it.substringAfterLast(CONFIG) else null }

            val has = own.mapNotNull { ABIS[kind(it)] }.distinct()
            val abi = device.abis.firstOrNull { it in has }
            if (has.isNotEmpty() && abi == null) throw OtherProcessor(has)

            val chosen = arrayListOf(base)
            for ((_, module) in own.groupBy { s -> s.head.configFor.ifEmpty { s.head.split!!.substringBefore(CONFIG, "").trimEnd('.') } }) {
                val densities = module.filter { kind(it) in DENSITIES }.sortedBy { DENSITIES[kind(it)] }
                val density = densities.firstOrNull { DENSITIES.getValue(kind(it)!!) >= device.densityDpi } ?: densities.lastOrNull()
                chosen += module.filter { s ->
                    val kind = kind(s)
                    when {
                        // A feature, or parts by something TAWC doesn't know: too much does no harm.
                        kind == null -> true
                        kind in ABIS -> ABIS[kind] == abi
                        kind in DENSITIES -> s === density
                        LANGUAGE.matches(kind.substringBefore('_')) && kind !in TEXTURES -> kind.substringBefore('_') in device.languages
                        else -> true
                    }
                }
            }
            return chosen
        }

        /** Would pass for a language. */
        private val TEXTURES = setOf("atc", "dds")
    }
}
