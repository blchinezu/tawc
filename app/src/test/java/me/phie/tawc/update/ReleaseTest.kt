package me.phie.tawc.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReleaseTest {
    private val sum = "ab".repeat(32)
    private fun json(tag: String = "v2.1.0", digest: String = "\"sha256:$sum\"", name: String = "tawc-v2.1.0-x-v8.apk") = """
        {"tag_name": "$tag", "body": "New since 2.0.0:\r\n\r\n- One **thing** in `x`.\r\n- [Another](https://a.b/c)\r\n", "assets": [
          {"name": "notes.txt", "size": 3, "browser_download_url": "https://github.com/a"},
          {"name": "$name", "size": 22433522, "digest": $digest, "browser_download_url": "https://github.com/x/tawc.apk"}]}
    """

    @Test
    fun whatGitHubSays() {
        val r = Release.parse(json())!!
        assertEquals(Release("2.1.0", listOf("One thing in x.", "Another"), "https://github.com/x/tawc.apk", 22433522, sum), r)
        assertEquals("", Release.parse(json(digest = "null"))!!.sha256)
        assertNull(Release.parse(json(name = "tawc.zip")))
        assertNull(Release.parse(json(tag = "nightly")))
        assertNull(Release.parse("""{"message": "API rate limit exceeded"}"""))
        assertNull(Release.parse("<html>"))
    }

    @Test
    fun notesWithoutAList() {
        assertEquals(listOf("Fixes", "It starts again."), Release.changes("## Fixes\n\nIt starts again.\n"))
        assertEquals(emptyList<String>(), Release.changes(""))
    }

    @Test
    fun newer() {
        assertTrue(Release.isNewer("2.0.1", "2.0.0"))
        assertTrue(Release.isNewer("2.10.0", "2.9.9"))
        assertTrue(Release.isNewer("3", "2.9.9"))
        assertFalse(Release.isNewer("2.0.0", "2.0"))
        assertFalse(Release.isNewer("1.80.0", "2.0.0"))
        assertFalse(Release.isNewer("2.1.0", "2.1.0-dev"))
        assertTrue(Release.isNewer("2.1.0", "2.0.0-redesign-v8"))
        assertTrue(Release.isNewer("2.2.0", "2.1.0-apk-install-v8"))
        assertFalse(Release.isNewer("2.1.0", "2.1.0-apk-install-v8"))
    }
}
