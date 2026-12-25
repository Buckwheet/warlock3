package warlockfe.warlock3.app

import java.io.File

/**
 * Stores local telemetry batch copies as JSON files under [dir], capped at [maxBytes] in total.
 * Each file is named `<sequence>-<safeId>.json` with a zero-padded sequence so filename order is
 * age order and repeated ids never overwrite an earlier copy.
 */
class TelemetryBatchRingBuffer(
    private val dir: File,
    private val maxBytes: Long = 5L * 1024L * 1024L,
) {
    private val lock = Any()
    private var nextSequence: Long = maxExistingSequence() + 1

    fun save(
        id: String,
        json: String,
    ): File =
        synchronized(lock) {
            dir.mkdirs()
            val sequence = nextSequence.toString().padStart(10, '0')
            val target = File(dir, "$sequence-${safeId(id)}.json")
            writeAtomically(target, json)
            nextSequence = maxExistingSequence() + 1
            prune(keep = target)
            target
        }

    fun list(): List<File> = dir.listFiles { f -> f.isFile }?.sortedByDescending { it.name } ?: emptyList()

    fun read(file: File): String = file.readText()

    fun deleteAll() {
        synchronized(lock) {
            dir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    /** Deletes lowest-sequence files until the directory fits [maxBytes], never deleting [keep]. */
    private fun prune(keep: File) {
        val files = dir.listFiles { f -> f.isFile }?.sortedBy { it.name } ?: return
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= maxBytes) break
            if (file.absolutePath == keep.absolutePath) continue
            total -= file.length()
            file.delete()
        }
    }

    private fun maxExistingSequence(): Long =
        dir
            .listFiles()
            ?.mapNotNull {
                SEQUENCE_PREFIX
                    .find(it.name)
                    ?.groupValues
                    ?.get(1)
                    ?.toLongOrNull()
            }?.maxOrNull()
            ?: 0L

    private fun safeId(id: String): String =
        id
            .map { c -> if (c.isLetterOrDigit() || c == '-' || c == '_') c else '_' }
            .joinToString("")
            .trim('_')
            .take(80)
            .ifEmpty { "batch" }

    private companion object {
        val SEQUENCE_PREFIX = Regex("^(\\d{10})-")
    }
}
