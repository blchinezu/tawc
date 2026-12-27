package me.phie.tawc.launcher

import android.net.Network
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MalformedURLException
import java.net.Socket
import java.net.URL
import java.util.Base64

/**
 * A website's own icon and name (notes/launcher.md "Websites as apps"):
 * what its page and its web app manifest name, else the usual places
 * (`/apple-touch-icon.png`, `/favicon.ico`). Only the site itself is
 * asked, never an icon service. Blocking.
 */
internal object WebIcon {
    /** [icon] is a PNG as [IconImport] makes it. */
    data class Site(val icon: ByteArray?, val name: String?)

    /** [size] is the longer edge the site states, guessed when it doesn't. */
    data class Candidate(val url: String, val size: Int, val maskable: Boolean = false, val svg: Boolean = false)

    class Page(val candidates: List<Candidate>, val manifest: String?, val name: String?, val refresh: String?)

    class Response(val url: String, val type: String, val body: ByteArray)

    fun look(client: Client, address: String, scratch: File): Site {
        // A site that turns this client away may still give its icon.
        var response = try {
            client.get(address, MAX_PAGE_BYTES)
        } catch (_: Refused) {
            Response(address, "", ByteArray(0))
        }
        var page = parsePage(text(response), response.url)
        if (page.candidates.isEmpty() && page.manifest == null && page.refresh != null) {
            runCatching { client.get(page.refresh!!, MAX_PAGE_BYTES) }.getOrNull()?.let {
                response = it
                page = parsePage(text(it), it.url)
            }
        }
        val manifest = page.manifest?.let { url ->
            runCatching { client.get(url, MAX_PAGE_BYTES) }.getOrNull()?.let { parseManifest(text(it), it.url) }
        }
        val named = page.candidates + manifest?.first.orEmpty()
        // Sent to another site, usually to log in: that one's icon only if the
        // site itself has none.
        val from = WebApp.hostOf(address)?.removePrefix("www.").orEmpty()
        val to = WebApp.hostOf(response.url)?.removePrefix("www.").orEmpty()
        val moved = from != to
        val best = Best(client, scratch)
        if (moved) best.tryAll(usualPlaces(address), GOOD_ENOUGH_PX)
        if (!moved || best.size == 0) {
            best.tryAll(ranked(named), GOOD_PX)
            if (best.size < GOOD_ENOUGH_PX) best.tryAll(usualPlaces(response.url), GOOD_ENOUGH_PX)
        }
        // A login on the same domain (accounts.google.com) still says which site
        // it is for; a company's own login page only talks about itself.
        val name = if (domain(from) == domain(to)) manifest?.second ?: page.name else null
        return Site(best.png, name)
    }

    private fun domain(host: String): String = host.split('.').takeLast(2).joinToString(".")

    /** The site answered, but with an error. */
    class Refused(code: Int) : IOException("HTTP $code")

    /** Downloads icons until one is big enough, and keeps the biggest. */
    private class Best(private val client: Client, private val scratch: File) {
        var png: ByteArray? = null
        var size = 0
        private var tries = 0

        fun tryAll(candidates: List<Candidate>, enough: Int) {
            for (c in candidates) {
                if (size >= enough || tries >= MAX_TRIES) return
                tries++
                val (bytes, px) = runCatching {
                    val r = if (c.url.startsWith("data:")) data(c.url) else client.get(c.url, MAX_ICON_BYTES)
                    IconImport.fromBytes(r.body, IconImport.isSvg(r.type, r.url) || looksLikeSvg(r.body), scratch)
                }.getOrNull() ?: continue
                if (px > size) {
                    png = bytes
                    size = px
                }
            }
        }
    }

    private fun looksLikeSvg(body: ByteArray): Boolean {
        val head = String(body, 0, minOf(body.size, 512), Charsets.UTF_8).trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        return head.startsWith("<svg") || (head.startsWith("<?xml") || head.startsWith("<!")) && "<svg" in head
    }

    private fun data(url: String): Response {
        val comma = url.indexOf(',')
        if (comma < 0) throw IOException("bad data address")
        val head = url.substring(5, comma)
        val body = url.substring(comma + 1)
        val bytes = if (head.endsWith(";base64")) {
            Base64.getMimeDecoder().decode(java.net.URLDecoder.decode(body.replace("+", "%2B"), "UTF-8"))
        } else {
            java.net.URLDecoder.decode(body.replace("+", "%2B"), "UTF-8").toByteArray()
        }
        return Response("", head.substringBefore(';'), bytes)
    }

    /** Best first: big enough for a tile, a plain one before a maskable
     *  one, a small download before a big one, an SVG after those. */
    fun ranked(candidates: List<Candidate>): List<Candidate> =
        candidates.distinctBy { it.url }.sortedWith(
            compareByDescending<Candidate> { minOf(it.size, GOOD_PX) - if (it.maskable) GOOD_PX / 2 else 0 }
                .thenBy { it.svg }
                .thenBy { it.size },
        )

    fun usualPlaces(address: String): List<Candidate> =
        listOf("/apple-touch-icon.png" to APPLE_PX, "/favicon.ico" to UNKNOWN_PX)
            .mapNotNull { (path, size) -> resolve(address, path)?.let { Candidate(it, size) } }

    private val TAG = Regex("""<(link|meta|base)\b((?:[^>"']|"[^"]*"|'[^']*')*)>""", RegexOption.IGNORE_CASE)
    private val ATTRIBUTE = Regex("""([a-z][a-z:-]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s"'>]+))""", RegexOption.IGNORE_CASE)
    private val TITLE = Regex("""<title\b[^>]*>([^<]*)</title""", RegexOption.IGNORE_CASE)
    private val COMMENT = Regex("""<!--.*?-->""", RegexOption.DOT_MATCHES_ALL)
    private val REFRESH = Regex("""^\s*[\d.]+\s*[;,]\s*url\s*=\s*['"]?([^'"]+)""", RegexOption.IGNORE_CASE)

    fun parsePage(html: String, address: String): Page {
        val text = COMMENT.replace(html, "")
        var base = address
        val icons = ArrayList<Candidate>()
        var manifest: String? = null
        var refresh: String? = null
        val meta = HashMap<String, String>()
        for (tag in TAG.findAll(text)) {
            val a = HashMap<String, String>()
            for (m in ATTRIBUTE.findAll(tag.groupValues[2])) {
                a.putIfAbsent(m.groupValues[1].lowercase(), unescape(m.groupValues.drop(2).firstOrNull { it.isNotEmpty() }.orEmpty()))
            }
            when (tag.groupValues[1].lowercase()) {
                "base" -> a["href"]?.let { base = resolve(address, it) ?: base }
                "meta" -> {
                    val content = a["content"] ?: continue
                    if (a["http-equiv"].equals("refresh", true)) {
                        refresh = REFRESH.find(content)?.groupValues?.get(1)?.let { resolve(base, it.trim()) }
                    }
                    (a["name"] ?: a["property"])?.let { meta.putIfAbsent(it.lowercase(), content) }
                }
                "link" -> {
                    val href = a["href"]?.trim()?.ifEmpty { null } ?: continue
                    val rel = a["rel"].orEmpty().lowercase().split(Regex("\\s+"))
                    val url = (if (href.startsWith("data:image/", true)) href else resolve(base, href)) ?: continue
                    when {
                        "manifest" in rel -> manifest = manifest ?: url
                        rel.any { it.startsWith("apple-touch-icon") } -> icons += Candidate(url, sizeOf(a["sizes"]) ?: APPLE_PX)
                        "icon" in rel -> {
                            val svg = IconImport.isSvg(a["type"], url.substringBefore('?')) || a["sizes"].equals("any", true)
                            icons += Candidate(url, if (svg) GOOD_PX else sizeOf(a["sizes"]) ?: UNKNOWN_PX, svg = svg)
                        }
                    }
                }
            }
        }
        val name = NAMES.firstNotNullOfOrNull { cleanName(meta[it]) }
            ?: cleanName(TITLE.find(text)?.groupValues?.get(1)?.let { shortTitle(unescape(it), address) })
        return Page(icons, manifest, name, refresh)
    }

    /** The manifest's icons and name. */
    fun parseManifest(json: String, address: String): Pair<List<Candidate>, String?> {
        val o = runCatching { JSONObject(json.trimStart('\uFEFF')) }.getOrNull() ?: return emptyList<Candidate>() to null
        val icons = ArrayList<Candidate>()
        val arr = o.optJSONArray("icons")
        for (i in 0 until (arr?.length() ?: 0)) {
            val icon = arr?.optJSONObject(i) ?: continue
            val src = (icon.opt("src") as? String)?.ifBlank { null } ?: continue
            val purpose = icon.optString("purpose").lowercase().split(' ').filter { it.isNotEmpty() }
            if (purpose == listOf("monochrome")) continue
            val url = (if (src.startsWith("data:image/", true)) src else resolve(address, src)) ?: continue
            val svg = IconImport.isSvg(icon.optString("type"), url.substringBefore('?'))
            icons += Candidate(
                url,
                if (svg) GOOD_PX else sizeOf(icon.optString("sizes")) ?: UNKNOWN_PX,
                maskable = "maskable" in purpose && "any" !in purpose,
                svg = svg,
            )
        }
        return icons to (cleanName(o.opt("short_name") as? String) ?: cleanName(o.opt("name") as? String))
    }

    private val NAMES = listOf("apple-mobile-web-app-title", "application-name", "og:site_name")

    private fun cleanName(raw: String?): String? =
        raw?.replace(Regex("\\s+"), " ")?.trim()?.take(MAX_NAME)?.trim()?.ifEmpty { null }

    /** `Site · what it says about itself` is `Site`: the part the host has, else the first. */
    private fun shortTitle(title: String, address: String): String {
        val parts = title.split(Regex("\\s+[|·\u2022:\\-\u2013\u2014]+\\s+|:\\s+")).map { it.trim() }.filter { it.isNotEmpty() }
        val host = WebApp.hostOf(address).orEmpty().filter(Char::isLetterOrDigit)
        return parts.firstOrNull { p -> p.lowercase().filter(Char::isLetterOrDigit).let { it.length > 1 && it in host } }
            ?: parts.firstOrNull() ?: title
    }

    private fun sizeOf(sizes: String?): Int? =
        Regex("""(\d+)\s*x\s*(\d+)""", RegexOption.IGNORE_CASE).findAll(sizes.orEmpty())
            .mapNotNull { m -> m.groupValues[1].toIntOrNull()?.takeIf { it in 1..4096 } }
            .maxOrNull()

    /** [link] as seen from [base]; null unless it is http(s). */
    fun resolve(base: String, link: String): String? = try {
        URL(URL(base), link.trim()).takeIf { it.protocol == "http" || it.protocol == "https" }?.toString()?.substringBefore('#')
    } catch (_: MalformedURLException) {
        null
    }

    private val ENTITY = Regex("&(#x[0-9a-f]+|#\\d+|amp|quot|apos|lt|gt|nbsp|middot|ndash|mdash);", RegexOption.IGNORE_CASE)

    private fun unescape(s: String): String = ENTITY.replace(s) { m ->
        when (val e = m.groupValues[1].lowercase()) {
            "amp" -> "&"
            "quot" -> "\""
            "apos" -> "'"
            "lt" -> "<"
            "gt" -> ">"
            "nbsp" -> " "
            "middot" -> "·"
            "ndash" -> "\u2013"
            "mdash" -> "\u2014"
            else -> {
                val code = if (e.startsWith("#x")) e.drop(2).toIntOrNull(16) else e.drop(1).toIntOrNull()
                if (code != null && Character.isValidCodePoint(code)) String(Character.toChars(code)) else m.value
            }
        }
    }

    private fun text(r: Response): String {
        val named = CHARSET.find(r.type)?.groupValues?.get(1)
            ?: CHARSET.find(String(r.body, 0, minOf(r.body.size, 1024), Charsets.ISO_8859_1))?.groupValues?.get(1)
        val charset = runCatching { charset(named!!) }.getOrDefault(Charsets.UTF_8)
        return String(r.body, charset)
    }

    private val CHARSET = Regex("""charset\s*=\s*["']?([\w.:-]+)""", RegexOption.IGNORE_CASE)

    /**
     * Fetches over [network], or the app's default one. TAWC allows no
     * plain http through Android's own client (its downloads rely on it,
     * `network_security_config.xml`), and most sites on a home network have
     * nothing else: those go over a socket of our own.
     */
    open class Client(private val network: Network?) {
        private val deadline = System.nanoTime() + TOTAL_MS * 1_000_000L

        open fun get(address: String, limit: Int): Response {
            var url = URL(address)
            repeat(MAX_REDIRECTS) {
                if (System.nanoTime() > deadline) throw IOException("timed out")
                val (response, location) = if (url.protocol == "https") https(url, limit) else plain(url, limit)
                if (location == null) return response
                url = URL(resolve(url.toString(), location) ?: throw IOException("bad redirect"))
            }
            throw IOException("too many redirects")
        }

        private fun https(url: URL, limit: Int): Pair<Response, String?> {
            val c = (network?.openConnection(url) ?: url.openConnection()) as HttpURLConnection
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = CONNECT_MS
                c.readTimeout = READ_MS
                for ((name, value) in HEADERS) c.setRequestProperty(name, value)
                val code = c.responseCode
                val location = c.getHeaderField("Location")
                if (code in 300..399 && location != null) return Response(url.toString(), "", ByteArray(0)) to location
                if (code !in 200..299) throw Refused(code)
                return Response(url.toString(), c.contentType.orEmpty(), c.inputStream.use { it.upTo(limit) }) to null
            } finally {
                c.disconnect()
            }
        }

        private fun plain(url: URL, limit: Int): Pair<Response, String?> {
            val host = url.host.removeSurrounding("[", "]")
            val to = (network?.getAllByName(host) ?: InetAddress.getAllByName(host)).first()
            (network?.socketFactory?.createSocket() ?: Socket()).use { socket ->
                socket.connect(InetSocketAddress(to, if (url.port > 0) url.port else 80), CONNECT_MS)
                socket.soTimeout = READ_MS
                val port = if (url.port > 0 && url.port != 80) ":${url.port}" else ""
                val request = "GET ${url.file.ifEmpty { "/" }.let { if (it.startsWith("?")) "/$it" else it }} HTTP/1.0\r\n" +
                    "Host: ${url.host}$port\r\n" + HEADERS.joinToString("") { (n, v) -> "$n: $v\r\n" } + "Connection: close\r\n\r\n"
                socket.getOutputStream().apply { write(request.toByteArray()); flush() }
                return parseHttp(url.toString(), socket.getInputStream().buffered(), limit)
            }
        }
    }

    /** One HTTP/1.x answer, and where it sends us, if it does. */
    fun parseHttp(url: String, input: InputStream, limit: Int): Pair<Response, String?> {
        fun line(): String {
            val out = ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0 || b == '\n'.code) break
                if (out.size() > 16 * 1024) throw IOException("header too long")
                out.write(b)
            }
            return out.toString("ISO-8859-1").trimEnd('\r')
        }
        val code = line().split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("not HTTP")
        val headers = HashMap<String, String>()
        while (headers.size < 200) {
            val l = line().ifEmpty { null } ?: break
            headers.putIfAbsent(l.substringBefore(':').trim().lowercase(), l.substringAfter(':', "").trim())
        }
        val location = headers["location"]
        if (code in 300..399 && location != null) return Response(url, "", ByteArray(0)) to location
        if (code !in 200..299) throw Refused(code)
        val body = if (headers["transfer-encoding"].orEmpty().contains("chunked", true)) {
            val out = ByteArrayOutputStream()
            while (out.size() < limit) {
                val n = line().substringBefore(';').trim().toIntOrNull(16) ?: break
                if (n <= 0) break
                out.write(input.upTo(minOf(n, limit - out.size())))
                line()
            }
            out.toByteArray()
        } else {
            input.upTo(minOf(headers["content-length"]?.toIntOrNull() ?: limit, limit))
        }
        return Response(url, headers["content-type"].orEmpty(), body) to null
    }

    private fun InputStream.upTo(limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        while (out.size() < limit) {
            val n = read(buf, 0, minOf(buf.size, limit - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** As big as a tile's icon is stored. */
    private const val GOOD_PX = IconImport.RASTER_PX
    /** Not worth looking further. */
    private const val GOOD_ENOUGH_PX = 96
    private const val APPLE_PX = 180
    private const val UNKNOWN_PX = 32
    private const val MAX_TRIES = 10
    private const val MAX_NAME = 40
    private const val MAX_PAGE_BYTES = 1024 * 1024
    private const val MAX_ICON_BYTES = 3 * 1024 * 1024
    private const val MAX_REDIRECTS = 8
    private const val CONNECT_MS = 6_000
    private const val READ_MS = 8_000
    private const val TOTAL_MS = 25_000L

    /** What Firefox sends when an address is typed: some sites (WhatsApp)
     *  answer anything else with an error or a page for phones. */
    private val HEADERS = listOf(
        "User-Agent" to "Mozilla/5.0 (X11; Linux aarch64; rv:140.0) Gecko/20100101 Firefox/140.0",
        "Accept" to "text/html,application/xhtml+xml,application/manifest+json,image/*;q=0.9,*/*;q=0.8",
        "Accept-Language" to "en-US,en;q=0.5",
        "Upgrade-Insecure-Requests" to "1",
        "Sec-Fetch-Dest" to "document",
        "Sec-Fetch-Mode" to "navigate",
        "Sec-Fetch-Site" to "none",
    )
}
