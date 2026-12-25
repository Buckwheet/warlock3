package warlockfe.warlock3.app

import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Stores local telemetry batch copies as JSON files under [dir], capped at [maxBytes] in total.
 * Each file is named `<sequence>-<safeId>.json` with a zero-padded sequence so filename order is
 * age order and repeated ids never overwrite an earlier copy.
 *
 * Sequence allocation and publication are coordinated per directory, so several buffers opened on
 * the same directory cannot hand out the same sequence or overwrite each other's batches.
 */
class TelemetryBatchRingBuffer(
    private val dir: File,
    private val maxBytes: Long = 5L * 1024L * 1024L,
) {
    private val lock: Any = directoryLock(dir)

    /**
     * Writes [json] as the next batch. Rejects a batch whose UTF-8 bytes exceed [maxBytes] before
     * writing or evicting anything; otherwise prunes older batches until the directory fits, and
     * fails (removing the new copy) if pruning cannot bring it within [maxBytes].
     */
    fun save(
        id: String,
        json: String,
    ): File =
        synchronized(lock) {
            if (json.toByteArray(Charsets.UTF_8).size > maxBytes) {
                throw IllegalArgumentException("telemetry batch exceeds maxBytes ($maxBytes)")
            }
            dir.mkdirs()
            val sequence = (maxExistingSequence() + 1).toString().padStart(10, '0')
            val target = File(dir, "$sequence-${safeId(id)}.json")
            writeAtomically(target, json)
            try {
                prune(keep = target)
            } catch (e: IOException) {
                target.delete()
                throw e
            }
            target
        }

    fun list(): List<File> =
        synchronized(lock) {
            dir.listFiles { f -> f.isFile }?.sortedByDescending { it.name } ?: emptyList()
        }

    fun read(file: File): String = file.readText()

    /** Deletes everything under [dir]; returns the entries whose deletion failed. */
    fun deleteAll(): List<File> =
        synchronized(lock) {
            dir.listFiles()?.filter { !it.deleteRecursively() } ?: emptyList()
        }

    /** Deletes lowest-sequence files until the directory fits [maxBytes], never deleting [keep]. */
    private fun prune(keep: File) {
        val files = dir.listFiles { f -> f.isFile }?.sortedBy { it.name } ?: return
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= maxBytes) break
            if (file.absolutePath == keep.absolutePath) continue
            val bytes = file.length()
            if (file.delete()) total -= bytes
        }
        if (total > maxBytes) throw IOException("telemetry batches still exceed maxBytes ($maxBytes) after pruning")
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

        private val directoryLocks = ConcurrentHashMap<String, Any>()

        /** One monitor per normalized directory path, shared by every buffer opened on it. */
        fun directoryLock(dir: File): Any {
            val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            return directoryLocks.computeIfAbsent(key) { Any() }
        }
    }
}
