package me.phie.tawc.syncthing

/**
 * Reads and edits Syncthing's `config.xml` (notes/syncthing.md).
 * Syncthing writes the file in one fixed form, one element per line, and
 * rewrites it whole on every change, so plain text edits are enough. Any
 * guest program can write the file: everything read here is checked
 * before it is used.
 */
internal object SyncthingConfig {

    /** What TAWC needs to reach one Syncthing's web GUI on loopback. */
    data class Gui(
        /** `127.0.0.1` or `::1`. */
        val host: String,
        val port: Int,
        /** Null when missing or not plain characters (it goes into a header). */
        val apiKey: String?,
        /** A GUI user is set, so the login token endpoint exists. */
        val auth: Boolean,
        val tls: Boolean,
        /** How long a login lasts unused, in seconds. */
        val sessionS: Long = DEFAULT_SESSION_S,
    ) {
        private val urlHost: String get() = if (host.contains(':')) "[$host]" else host

        /** The value of a request's Host header. */
        val hostHeader: String get() = "$urlHost:$port"

        /** The GUI's start page. */
        val baseUrl: String get() = (if (tls) "https" else "http") + "://" + hostHeader + "/"
    }

    /** Syncthing's sync port when `listenAddress` is `default`. */
    const val DEFAULT_SYNC_PORT = 22000

    /** Syncthing's default session length (a week). */
    const val DEFAULT_SESSION_S = 604800L

    private val GUI_BLOCK = Regex("""<gui\b([^>]*)>(.*?)</gui>""", RegexOption.DOT_MATCHES_ALL)
    private val OPTIONS_BLOCK = Regex("""<options>(.*?)</options>""", RegexOption.DOT_MATCHES_ALL)
    private val API_KEY = Regex("""[A-Za-z0-9_.\-]{1,128}""")
    private val PORT_SUFFIX = Regex(""":(\d{1,5})$""")

    private fun element(block: String, name: String): String? =
        Regex("""<$name>([^<]*)</$name>""").find(block)?.groupValues?.get(1)

    fun readGui(xml: String): Gui? {
        val m = GUI_BLOCK.find(xml) ?: return null
        val attrs = m.groupValues[1]
        val body = m.groupValues[2]
        val (host, port) = loopbackAddress(element(body, "address") ?: return null) ?: return null
        return Gui(
            host = host,
            port = port,
            apiKey = element(body, "apikey")?.takeIf { API_KEY.matches(it) },
            auth = !element(body, "user").isNullOrEmpty(),
            tls = Regex("""\btls="true"""").containsMatchIn(attrs),
            sessionS = sessionSeconds(xml)?.takeIf { it > 0 } ?: DEFAULT_SESSION_S,
        )
    }

    /**
     * [address] as (host to connect to, port), when it is reachable on
     * this device's loopback: `127.0.0.1`, `localhost`, `::1`, or every
     * interface (`0.0.0.0`, `::`, empty host). A LAN address or a unix
     * socket gives null.
     */
    fun loopbackAddress(address: String): Pair<String, Int>? {
        val a = address.trim().removePrefix("http://").removePrefix("https://").trimEnd('/')
        val portText = PORT_SUFFIX.find(a)?.groupValues?.get(1) ?: return null
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        val host = a.removeSuffix(":$portText").removePrefix("[").removeSuffix("]")
        return when (host) {
            "127.0.0.1", "localhost", "0.0.0.0", "" -> "127.0.0.1" to port
            "::1" -> "::1" to port
            "::" -> "127.0.0.1" to port
            else -> null
        }
    }

    /** Ports the GUI and the sync listeners of this config use, to keep other distros off them. */
    fun usedPorts(xml: String): Set<Int> {
        val ports = HashSet<Int>()
        readGui(xml)?.let { ports += it.port }
        val options = OPTIONS_BLOCK.find(xml)?.groupValues?.get(1) ?: return ports
        for (m in Regex("""<listenAddress>([^<]*)</listenAddress>""").findAll(options)) {
            val a = m.groupValues[1].trim()
            when {
                a == "default" -> ports += DEFAULT_SYNC_PORT
                a.startsWith("tcp") || a.startsWith("quic") ->
                    PORT_SUFFIX.find(a)?.groupValues?.get(1)?.toIntOrNull()?.let { ports += it }
            }
        }
        return ports
    }

    /** The GUI's session length in seconds, when the config has the setting (Syncthing 2.1+). */
    fun sessionSeconds(xml: String): Long? {
        val body = GUI_BLOCK.find(xml)?.groupValues?.get(2) ?: return null
        return element(body, "sessionCookieDurationS")?.trim()?.toLongOrNull()
    }

    fun withGuiAddress(xml: String, address: String): String =
        inGui(xml) { it.replaceFirst(Regex("""<address>[^<]*</address>"""), "<address>$address</address>") }

    fun withSessionSeconds(xml: String, seconds: Long): String =
        inGui(xml) {
            it.replaceFirst(
                Regex("""<sessionCookieDurationS>[^<]*</sessionCookieDurationS>"""),
                "<sessionCookieDurationS>$seconds</sessionCookieDurationS>",
            )
        }

    fun withStartBrowser(xml: String, on: Boolean): String =
        inOptions(xml) { it.replaceFirst(Regex("""<startBrowser>[^<]*</startBrowser>"""), "<startBrowser>$on</startBrowser>") }

    /**
     * Sync on [port] instead of the default 22000: `default` becomes its
     * three parts (TCP, QUIC, relays) with the port. A config that lists
     * its own addresses is left alone.
     */
    fun withSyncPort(xml: String, port: Int): String {
        if (port == DEFAULT_SYNC_PORT) return xml
        return inOptions(xml) { body ->
            val line = Regex("""(?m)^([ \t]*)<listenAddress>default</listenAddress>""").find(body) ?: return@inOptions body
            val indent = line.groupValues[1]
            val replacement = listOf(
                "tcp://0.0.0.0:$port",
                "quic://0.0.0.0:$port",
                "dynamic+https://relays.syncthing.net/endpoint",
            ).joinToString("\n") { "$indent<listenAddress>$it</listenAddress>" }
            body.replaceRange(line.range, replacement)
        }
    }

    private fun inGui(xml: String, edit: (String) -> String): String {
        val m = GUI_BLOCK.find(xml) ?: return xml
        val body = m.groups[2]!!
        return xml.replaceRange(body.range, edit(body.value))
    }

    private fun inOptions(xml: String, edit: (String) -> String): String {
        val m = OPTIONS_BLOCK.find(xml) ?: return xml
        val body = m.groups[1]!!
        return xml.replaceRange(body.range, edit(body.value))
    }

    /** The first port from [first] (within [span]) not in [taken] for which [isFree] holds. */
    fun pickPort(first: Int, taken: Set<Int>, span: Int = 100, isFree: (Int) -> Boolean): Int? =
        (first until first + span).firstOrNull { it !in taken && isFree(it) }
}
