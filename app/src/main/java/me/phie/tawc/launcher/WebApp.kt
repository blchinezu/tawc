package me.phie.tawc.launcher

import me.phie.tawc.PointerEmulation
import me.phie.tawc.install.Sh
import org.json.JSONObject
import java.io.File

/**
 * A website as an app (notes/launcher.md "Websites as apps"): what a
 * shortcut's `web` field holds. Pure, so it is unit-tested.
 */
data class WebApp(
    val url: String,
    /** Used instead of [url] while the distro is on a VPN ([WebApps.onVpn]). */
    val vpnUrl: String? = null,
    /** The browser's entry id; null picks one ([browserFor]). */
    val browser: String? = null,
    /** Only the page: no address bar, no tabs. */
    val kiosk: Boolean = false,
    /** The icon came from the website, so a new address looks for a new one. */
    val siteIcon: Boolean = false,
    /** Back on screen after a pause, its page loads again (Firefox, Zen). */
    val reload: Boolean = false,
) {
    fun address(onVpn: Boolean): String = vpnUrl?.takeIf { onVpn } ?: url

    /** On this device, so there without a network. */
    val isLocal: Boolean
        get() = url.isEmpty() || hostOf(url).let { it == "localhost" || it == "[::1]" || it?.startsWith("127.") == true }

    fun toJson(): JSONObject = JSONObject().apply {
        if (url.isNotEmpty()) put("url", url)
        vpnUrl?.let { put("vpnUrl", it) }
        browser?.let { put("browser", it) }
        if (kiosk) put("kiosk", true)
        if (siteIcon) put("siteIcon", true)
        if (reload) put("reload", true)
    }

    /** How a browser is told to give a site a window of its own. */
    enum class Kind {
        /** Firefox, Zen: TAWC's command in `tawc.cfg` ([me.phie.tawc.install.FirefoxDefaults]). */
        GECKO,
        CHROMIUM,
        OTHER,
    }

    companion object {
        /** What the form for a new website starts with. */
        val NEW = WebApp(url = "", kiosk = true)

        /** What touch does without a choice, whatever Settings says:
         *  browsers know touch, and a pointer that follows it hovers. */
        val POINTER = PointerEmulation.NONE

        /** Syncthing's page, as long as its tile isn't edited. */
        val OWN = NEW

        /** Without an address: Syncthing's, which TAWC knows ([OWN]). */
        fun fromJson(o: JSONObject?): WebApp? {
            fun str(k: String) = (o?.opt(k) as? String)?.ifBlank { null }
            return WebApp(
                url = if (o?.has("url") == false) "" else DefaultBrowser.webLink(str("url")) ?: return null,
                vpnUrl = DefaultBrowser.webLink(str("vpnUrl")),
                browser = str("browser"),
                kiosk = o?.opt("kiosk") == true,
                siteIcon = o?.opt("siteIcon") == true,
                reload = o?.opt("reload") == true,
            )
        }

        private val SCHEME = Regex("^[a-z][a-z0-9+.-]*://", RegexOption.IGNORE_CASE)
        private val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")

        /**
         * What the user typed as an address, or null if it can't be one.
         * Without a scheme it is https, except for what usually has no
         * certificate: an IP address or a name of the local network.
         */
        fun normalize(typed: String): String? {
            val text = typed.trim()
            if (text.isEmpty() || text.any { it.isWhitespace() }) return null
            val full = if (SCHEME.containsMatchIn(text)) text else {
                val host = hostOf("http://$text") ?: return null
                val local = IPV4.matches(host) || host.startsWith("[") || '.' !in host ||
                    LOCAL_SUFFIXES.any { host.endsWith(it) }
                (if (local) "http://" else "https://") + text
            }
            return DefaultBrowser.webLink(full)?.takeIf { hostOf(it) != null }
        }

        private val LOCAL_SUFFIXES = listOf(".local", ".lan", ".home", ".internal", ".home.arpa")

        /** [url]'s host in lower case, or null. */
        fun hostOf(url: String): String? =
            Regex("^[a-z][a-z0-9+.-]*://(?:[^/?#@]*@)?(\\[[^\\]]+]|[^/?#:]+)", RegexOption.IGNORE_CASE)
                .find(url)?.groupValues?.get(1)?.lowercase()?.takeIf { it.any(Char::isLetterOrDigit) }

        /** A name for a site that says none: its host without `www.`. */
        fun nameFor(url: String): String = hostOf(url)?.removePrefix("www.") ?: url

        fun kindOf(rootfs: File, exec: String): Kind {
            val program = ChromiumVulkan.programFile(rootfs, exec) ?: return Kind.OTHER
            return when {
                File(program.parentFile, "libxul.so").isFile -> Kind.GECKO
                // A wrapper script in /usr/bin, like Debian's firefox-esr.
                File(rootfs, "usr/lib/${program.name}/libxul.so").isFile -> Kind.GECKO
                ChromiumVulkan.isChromiumFamily(rootfs, exec) -> Kind.CHROMIUM
                else -> Kind.OTHER
            }
        }

        /**
         * The browser of a site: the one picked for it, else the default
         * browser when it is in this distro, else the first one here that
         * isn't hidden, Firefox and Zen before others: only they do all of
         * this ([command]).
         */
        fun browserFor(
            entries: List<LauncherEntry>,
            picked: String?,
            default: String?,
            kind: (LauncherEntry) -> Kind,
        ): LauncherEntry? {
            val browsers = browsers(entries)
            return browsers.firstOrNull { it.id == picked }
                ?: browsers.firstOrNull { it.id == default }
                ?: browsers.minByOrNull { (if (it.hidden) 2 else 0) + (if (kind(it) == Kind.GECKO) 0 else 1) }
        }

        fun browsers(entries: List<LauncherEntry>): List<LauncherEntry> =
            entries.filter { it.browser && !it.terminal && it.web == null }

        /**
         * [browser] opening [address] in a window named [id]. Firefox and
         * Zen get TAWC's flags: the same window again for the same [id],
         * and nothing but the page with [kiosk]; an open window stays where
         * it is without [raise], and keeps its page with [keepPage], when
         * [address] is the site's other address. Without that handler they
         * ignore TAWC's flags and open a plain new window.
         * Chromium's own site windows never have an address bar.
         */
        fun command(
            browser: String,
            kind: Kind,
            id: String,
            address: String,
            kiosk: Boolean,
            raise: Boolean = true,
            keepPage: Boolean = false,
        ): String {
            val url = Sh.quote(address)
            return browser.trim() + when (kind) {
                Kind.GECKO -> " --tawc-web ${Sh.quote(id)} --tawc-bars ${if (kiosk) "no" else "yes"}" +
                    (if (raise) "" else " --tawc-raise no") + (if (keepPage) " --tawc-page keep" else "") +
                    " --new-window $url"
                Kind.CHROMIUM -> if (kiosk) " --app=$url" else " --new-window $url"
                Kind.OTHER -> " $url"
            }
        }

        /** For a TAWC from before websites, which runs the entry's command. */
        fun plainCommand(browser: String?, kind: Kind?, address: String): String {
            val url = Sh.quote(address)
            if (browser == null) return "xdg-open $url"
            return browser.trim() + (if (kind == Kind.OTHER) " " else " --new-window ") + url
        }
    }
}
