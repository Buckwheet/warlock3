package warlockfe.warlock3.core.webui

import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

object GtkWebUiShim {
    const val WEBUI_URL_PREFIX = LichWebUiUrl.WEBUI_URL_PREFIX

    private const val SHIM_RESOURCE_PATH = "/warlock/gtk_webui_shim.rb"
    private const val SHIM_FILE_NAME = "gtk_webui_shim.rb"

    fun extractShimTo(directory: Path): Path {
        val resource =
            GtkWebUiShim::class.java.getResourceAsStream(SHIM_RESOURCE_PATH)
                ?: error("Missing WebUI shim resource: $SHIM_RESOURCE_PATH")
        val bytes = resource.use { it.readBytes() }
        Files.createDirectories(directory)
        val target = directory.resolve(SHIM_FILE_NAME)
        val existing = if (Files.isRegularFile(target)) Files.readAllBytes(target) else null
        if (existing == null || !existing.contentEquals(bytes)) {
            val tempFile = Files.createTempFile(directory, "$SHIM_FILE_NAME.", ".tmp")
            try {
                Files.write(tempFile, bytes)
                try {
                    Files.move(
                        tempFile,
                        target,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE,
                    )
                } catch (_: AtomicMoveNotSupportedException) {
                    Files.move(tempFile, target, StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                Files.deleteIfExists(tempFile)
            }
        }
        return target
    }

    fun parseWebUiUrl(line: String): String? = LichWebUiUrl.parse(line)
}
