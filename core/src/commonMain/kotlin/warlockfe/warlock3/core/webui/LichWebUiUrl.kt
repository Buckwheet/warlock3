package warlockfe.warlock3.core.webui

/** Parses the loopback WebUI endpoint line the Lich GTK-to-WebUI shim writes to proxy stdout. */
object LichWebUiUrl {
    const val WEBUI_URL_PREFIX = "WARLOCK_WEBUI_URL="

    private val loopbackUrl =
        Regex("""^ws://(?:127\.0\.0\.1|localhost):[0-9]+(?:/[^\s]*)?$""")

    fun parse(line: String): String? {
        if (!line.startsWith(WEBUI_URL_PREFIX)) return null
        val url = line.removePrefix(WEBUI_URL_PREFIX).trim()
        if (!loopbackUrl.matches(url)) return null
        return url
    }
}
