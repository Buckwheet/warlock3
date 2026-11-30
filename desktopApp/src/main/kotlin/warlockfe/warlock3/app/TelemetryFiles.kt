package warlockfe.warlock3.app

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/** Readers see either the old or the new content, never a partial file. The temp file lives beside the target so the move stays on one filesystem. */
internal fun writeAtomically(
    target: File,
    text: String,
) {
    val dir = target.absoluteFile.parentFile
    dir.mkdirs()
    val tmp = File(dir, "${target.name}.${UUID.randomUUID()}.tmp")
    try {
        tmp.writeText(text)
        var attempt = 0
        while (true) {
            try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                break
            } catch (e: java.nio.file.AccessDeniedException) {
                attempt++
                if (attempt >= 200) throw e
                Thread.sleep(5)
            }
        }
    } finally {
        tmp.delete()
    }
}
