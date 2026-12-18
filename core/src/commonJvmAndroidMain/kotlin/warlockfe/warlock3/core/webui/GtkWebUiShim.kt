package warlockfe.warlock3.core.webui

import java.nio.file.Files
import java.nio.file.Path

object GtkWebUiShim {
    const val WEBUI_URL_PREFIX = "WARLOCK_WEBUI_URL="

    private const val SHIM_RESOURCE_PATH = "/warlock/gtk_webui_shim.rb"
    private const val SHIM_FILE_NAME = "gtk_webui_shim.rb"
    private val loopbackUrl =
        Regex("""^ws://(?:127\.0\.0\.1|localhost):[0-9]+(?:/[^\s]*)?$""")

    fun extractShimTo(directory: Path): Path {
        val resource =
            GtkWebUiShim::class.java.getResourceAsStream(SHIM_RESOURCE_PATH)
                ?: error("Missing WebUI shim resource: $SHIM_RESOURCE_PATH")
        val bytes = resource.use { it.readBytes() }
        Files.createDirectories(directory)
        val target = directory.resolve(SHIM_FILE_NAME)
        val existing = if (Files.isRegularFile(target)) Files.readAllBytes(target) else null
        if (existing == null || !existing.contentEquals(bytes)) {
            Files.write(target, bytes)
        }
        return target
    }

    fun parseWebUiUrl(line: String): String? {
        if (!line.startsWith(WEBUI_URL_PREFIX)) return null
        val url = line.removePrefix(WEBUI_URL_PREFIX).trim()
        if (!loopbackUrl.matches(url)) return null
        return url
    }
}
