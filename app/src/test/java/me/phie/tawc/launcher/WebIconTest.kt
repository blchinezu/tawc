package me.phie.tawc.launcher

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** [WebIcon]'s reading of pages, manifests and plain HTTP. */
class WebIconTest {
    private val page = "https://app.example.com/x/index.html"

    @Test
    fun findsThePagesIcons() {
        val p = WebIcon.parsePage(
            """
            <!doctype html><html><head><title>
              Example &amp; Co &#183; Everything you need</title>
            <!-- <link rel="icon" href="/commented.png"> -->
            <LINK REL="shortcut icon" HREF='/favicon.ico'>
            <link href=/i/32.png sizes=32x32 rel=icon type=image/png>
            <link rel="icon" type="image/svg+xml" href="logo.svg?v=1&amp;b=2">
            <link rel="apple-touch-icon" href="//cdn.example.net/touch.png">
            <link rel="apple-touch-icon-precomposed" sizes="152x152" href="t152.png">
            <link rel="mask-icon" href="mask.svg"><link rel="stylesheet" href="a.css">
            <link rel="icon" href="data:image/png;base64,AAAA" sizes="16x16">
            <link rel="manifest" href="../app.webmanifest">
            """.trimIndent(),
            page,
        )
        assertEquals(
            listOf(
                WebIcon.Candidate("https://app.example.com/favicon.ico", 32),
                WebIcon.Candidate("https://app.example.com/i/32.png", 32),
                WebIcon.Candidate("https://app.example.com/x/logo.svg?v=1&b=2", 256, svg = true),
                WebIcon.Candidate("https://cdn.example.net/touch.png", 180),
                WebIcon.Candidate("https://app.example.com/x/t152.png", 152),
                WebIcon.Candidate("data:image/png;base64,AAAA", 16),
            ),
            p.candidates,
        )
        assertEquals("https://app.example.com/app.webmanifest", p.manifest)
        assertEquals("Example & Co", p.name)
        assertNull(p.refresh)
    }

    @Test
    fun followsBaseAndRefresh() {
        val p = WebIcon.parsePage(
            """<base href="/deep/"><meta http-equiv="refresh" content="0; url='login.html'"><link rel=icon href=i.png>""",
            page,
        )
        assertEquals("https://app.example.com/deep/i.png", p.candidates.single().url)
        assertEquals("https://app.example.com/deep/login.html", p.refresh)
    }

    @Test
    fun namesComeFromTheSiteItself() {
        fun name(html: String, at: String = page) = WebIcon.parsePage(html, at).name
        assertEquals("Short", name("""<title>Long title</title><meta name="application-name" content="Short">"""))
        assertEquals("GitHub", name("<title>Change is constant. GitHub keeps you ahead. · GitHub</title>", "https://github.com/"))
        assertEquals("phone", name("<title>phone | Syncthing</title>", "http://127.0.0.1:8384/"))
        assertEquals("Hacker News", name("<title>Hacker News</title>"))
        assertNull(name("<title> </title>"))
        assertNull(name("no html at all"))
    }

    @Test
    fun readsTheManifest() {
        val (icons, name) = WebIcon.parseManifest(
            """{"name":"Example Application","short_name":"Example","icons":[
              {"src":"mono.png","sizes":"512x512","purpose":"monochrome"},
              {"src":"mask.png","sizes":"512x512","purpose":"maskable"},
              {"src":"/any.png","sizes":"192x192 256x256","purpose":"any maskable"},
              {"src":"v.svg","type":"image/svg+xml","sizes":"any"},{"sizes":"1x1"}]}""",
            "https://app.example.com/app/manifest.json",
        )
        assertEquals("Example", name)
        assertEquals(
            listOf(
                WebIcon.Candidate("https://app.example.com/app/mask.png", 512, maskable = true),
                WebIcon.Candidate("https://app.example.com/any.png", 256),
                WebIcon.Candidate("https://app.example.com/app/v.svg", 256, svg = true),
            ),
            icons,
        )
        assertEquals(emptyList<WebIcon.Candidate>() to null, WebIcon.parseManifest("<html>", page))
    }

    @Test
    fun ranksWhatFitsATile() {
        fun c(n: String, size: Int, maskable: Boolean = false, svg: Boolean = false) = WebIcon.Candidate(n, size, maskable, svg)
        val all = listOf(c("16", 16), c("mask", 512, maskable = true), c("svg", 256, svg = true), c("512", 512), c("180", 180), c("256", 256), c("16", 16))
        assertEquals(listOf("256", "512", "svg", "180", "mask", "16"), WebIcon.ranked(all).map { it.url })
    }

    @Test
    fun onlyWebAddressesResolve() {
        assertEquals("https://b.example/x", WebIcon.resolve(page, "https://b.example/x#frag"))
        assertNull(WebIcon.resolve(page, "javascript:alert(1)"))
        assertNull(WebIcon.resolve(page, "file:///etc/passwd"))
        assertEquals("https://app.example.com/apple-touch-icon.png", WebIcon.usualPlaces(page).first().url)
    }

    private fun http(text: String, limit: Int = 100) = WebIcon.parseHttp("http://a.example/", text.byteInputStream(Charsets.ISO_8859_1), limit)

    @Test
    fun readsPlainHttp() {
        val (r, to) = http("HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: 4\r\n\r\nabcdEXTRA")
        assertNull(to)
        assertEquals("image/png", r.type)
        assertEquals("abcd", String(r.body))
        assertEquals("to the end", String(http("HTTP/1.0 200 OK\n\nto the end").first.body))
        assertEquals("abcdef", String(http("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n4\r\nabcd\r\n2;x=y\r\nef\r\n0\r\n\r\n").first.body))
        assertEquals(5, http("HTTP/1.1 200 OK\r\n\r\n0123456789", limit = 5).first.body.size)
        assertEquals("/login", http("HTTP/1.1 302 Found\r\nLocation: /login\r\n\r\n").second)
        for (bad in listOf("HTTP/1.1 404 Not Found\r\n\r\n", "SSH-2.0-OpenSSH_9\r\n", "")) {
            assertTrue(bad, runCatching { http(bad) }.exceptionOrNull() is IOException)
        }
    }
}
