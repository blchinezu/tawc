package me.phie.tawc.apk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkFileTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val phone = DeviceTraits(listOf("arm64-v8a", "armeabi-v7a"), 420, setOf("en", "ro"))

    /** A compiled manifest with nothing but its first element. */
    private fun manifest(utf8: Boolean = false, vararg own: Pair<String, String>): ByteArray {
        val strings = listOf("manifest", "http://schemas.android.com/apk/res/android", "versionCode") + own.flatMap { listOf(it.first, it.second) }
        val texts = ByteArrayOutputStream()
        val offsets = strings.map { s ->
            texts.size().also {
                if (utf8) texts.write(byteArrayOf(s.length.toByte(), s.length.toByte()) + s.toByteArray() + 0)
                else texts.write(byteArrayOf(s.length.toByte(), 0) + s.toByteArray(Charsets.UTF_16LE) + byteArrayOf(0, 0))
            }
        }
        while (texts.size() % 4 != 0) texts.write(0)
        val poolSize = 28 + 4 * strings.size + texts.size()
        val count = own.size + 1
        val elementSize = 36 + 20 * count
        return ByteBuffer.allocate(8 + poolSize + elementSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(3).putShort(8).putInt(capacity())
            putShort(1).putShort(28).putInt(poolSize).putInt(strings.size).putInt(0).putInt(if (utf8) 0x100 else 0).putInt(28 + 4 * strings.size).putInt(0)
            offsets.forEach(::putInt)
            put(texts.toByteArray())
            putShort(0x102).putShort(16).putInt(elementSize).putInt(1).putInt(-1)
            putInt(-1).putInt(0).putShort(20).putShort(20).putShort(count.toShort()).putShort(0).putShort(0).putShort(0)
            putInt(1).putInt(2).putInt(-1).putInt(0x10000008).putInt(5)
            own.indices.forEach { i -> putInt(-1).putInt(3 + 2 * i).putInt(4 + 2 * i).putInt(0x03000008).putInt(4 + 2 * i) }
        }.array()
    }

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { out ->
        ZipOutputStream(out).use { z ->
            for ((name, bytes) in files) {
                z.putNextEntry(ZipEntry(name))
                z.write(bytes)
            }
        }
    }.toByteArray()

    private fun apk(split: String? = null, configFor: String? = null, pkg: String = "com.app") = zip(
        "classes.dex" to ByteArray(10),
        "AndroidManifest.xml" to manifest(
            utf8 = split != null,
            *listOfNotNull("package" to pkg, split?.let { "split" to it }, configFor?.let { "configForSplit" to it }).toTypedArray(),
        ),
    )

    private fun file(bytes: ByteArray) = File(tmp.root, "file").also { it.writeBytes(bytes) }

    private fun chosen(device: DeviceTraits, vararg files: Pair<String, ByteArray>): List<String?> = ApkFile.open(file(zip(*files)), device).use { apk ->
        assertEquals(listOf("base.apk") + (1 until apk.parts.size).map { "$it.apk" }, apk.parts.map { it.name })
        apk.parts.map { p ->
            val bytes = p.open().use { it.readBytes() }
            assertEquals(p.size, bytes.size.toLong())
            java.util.zip.ZipInputStream(bytes.inputStream()).use { z ->
                generateSequence { z.nextEntry }.first { it.name == "AndroidManifest.xml" }
                ManifestHead.read(z.readBytes())!!.split
            }
        }
    }

    @Test
    fun manifests() {
        assertEquals(ManifestHead("com.app", null, ""), ManifestHead.read(manifest(false, "package" to "com.app")))
        assertEquals(
            ManifestHead("com.app", "game.config.hdpi", "game"),
            ManifestHead.read(manifest(true, "package" to "com.app", "split" to "game.config.hdpi", "configForSplit" to "game")),
        )
        assertNull(ManifestHead.read("<manifest package=\"a\"/>".toByteArray()))
        assertNull(ManifestHead.read(ByteArray(0)))
        val whole = manifest(false, "package" to "com.app")
        for (n in whole.indices) ManifestHead.read(whole.copyOf(n))
    }

    @Test
    fun anApkIsTakenAsItIs() {
        val bytes = apk()
        ApkFile.open(file(bytes), phone).use { a ->
            assertEquals(listOf("base.apk"), a.parts.map { it.name })
            assertEquals(bytes.size.toLong(), a.parts.single().size)
            assertEquals(File(tmp.root, "file"), a.base(tmp.root))
        }
    }

    /** `.xapk`: names say little, and games have extra files. */
    @Test
    fun partsForThisDevice() {
        val files = arrayOf(
            "manifest.json" to ByteArray(3),
            "com.app.apk" to apk(),
            "config.arm64_v8a.apk" to apk("config.arm64_v8a"),
            "config.armeabi_v7a.apk" to apk("config.armeabi_v7a"),
            "config.x86.apk" to apk("config.x86"),
            "config.en.apk" to apk("config.en"),
            "config.fr.apk" to apk("config.fr"),
            "config.xhdpi.apk" to apk("config.xhdpi"),
            "config.xxhdpi.apk" to apk("config.xxhdpi"),
            "config.xxxhdpi.apk" to apk("config.xxxhdpi"),
            "maps.apk" to apk("maps"),
            "maps.arm.apk" to apk("maps.config.arm64_v8a", "maps"),
            "maps.mdpi.apk" to apk("maps.config.mdpi", "maps"),
            "Android/obb/com.app/main.5.com.app.obb" to ByteArray(77),
            "Android/obb/com.app/no spaces.obb" to ByteArray(1),
            "Android/obb/other/main.5.other.obb" to ByteArray(1),
        )
        assertEquals(
            setOf(null, "config.arm64_v8a", "config.en", "config.xxhdpi", "maps", "maps.config.arm64_v8a", "maps.config.mdpi"),
            chosen(phone, *files).toSet(),
        )
        assertEquals(null, chosen(phone, *files).first())
        ApkFile.open(file(zip(*files)), phone).use { assertEquals(listOf("main.5.com.app.obb" to 77L), it.obb.map { o -> o.name to o.size }) }
        // Only the older processor, and a sharper screen than any part is for.
        val old = DeviceTraits(listOf("armeabi-v7a", "armeabi"), 700, setOf("de"))
        assertEquals(setOf(null, "config.armeabi_v7a", "config.xxxhdpi", "maps", "maps.config.mdpi"), chosen(old, *files).toSet())
    }

    /** `.apks` from Google's own tool: one of everything for each range of Android versions. */
    @Test
    fun oneOfEachPart() {
        val files = arrayOf(
            "toc.pb" to ByteArray(3),
            "splits/base-arm64_v8a_2.apk" to apk("config.arm64_v8a"),
            "splits/base-arm64_v8a.apk" to apk("config.arm64_v8a"),
            "splits/base-master_2.apk" to apk(),
            "splits/base-master.apk" to apk(),
            "standalones/standalone-arm64_v8a.apk" to apk(),
        )
        assertEquals(listOf(null, "config.arm64_v8a"), chosen(phone, *files))
        ApkFile.open(file(zip(*files)), phone).use { a ->
            assertEquals(files.toMap().getValue("splits/base-master.apk").size.toLong(), a.parts[0].size)
        }
    }

    @Test
    fun whatIsNoApp() {
        assertThrows(ApkFile.NotAnApp::class.java) { ApkFile.open(file("text".toByteArray()), phone) }
        assertThrows(ApkFile.NotAnApp::class.java) { ApkFile.open(file(zip("a.txt" to ByteArray(1))), phone) }
        assertThrows(ApkFile.NotAnApp::class.java) { ApkFile.open(file(zip("only.apk" to apk("config.en"))), phone) }
        val e = assertThrows(ApkFile.OtherProcessor::class.java) {
            ApkFile.open(file(zip("base.apk" to apk(), "x.apk" to apk("config.x86_64"))), phone)
        }
        assertEquals(listOf("x86_64"), e.has)
    }
}
