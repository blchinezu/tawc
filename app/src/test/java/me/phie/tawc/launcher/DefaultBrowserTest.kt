package me.phie.tawc.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** [DefaultBrowser.webLink]: any Android app can send a link. */
class DefaultBrowserTest {
    @Test
    fun webLinksPass() {
        for (link in listOf(
            "https://example.com",
            "http://example.com/a?b=c&d=%20e#f",
            "HTTPS://Example.com/",
            "https://example.com/it's \$(here)",
            "https://ж.рф/",
        )) assertEquals(link, DefaultBrowser.webLink(link))
        assertEquals("https://example.com", DefaultBrowser.webLink(" https://example.com\n"))
    }

    @Test
    fun anythingElseIsRefused() {
        for (link in listOf(
            null, "", "--new-window", "-P", "file:///etc/passwd", "javascript:alert(1)", "https://", "https:x",
            "about:config", "example.com", "https://a\nb", "https://a\u0000b", "--x https://a",
            "https://a/" + "x".repeat(64 * 1024),
        )) assertNull("$link".take(40), DefaultBrowser.webLink(link))
    }
}
