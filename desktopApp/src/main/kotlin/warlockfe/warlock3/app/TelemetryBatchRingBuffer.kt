package warlockfe.warlock3.app

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.FileFilter
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Stores local telemetry batch copies as JSON files under [dir], capped at [maxBytes] in total.
 * Each file is named `<sequence>-<safeId>.json` with a zero-padded sequence so filename order is
 * age order and repeated ids never overwrite an earlier copy. Sequence allocation and publication
 * are coordinated per directory across buffer instances.
 */
class TelemetryBatchRingBuffer(
    private val dir: File,
    private val maxBytes: Long = 5L * 1024L * 1024L,
) {
    private val lock: Any = directoryLock(dir)
    private val _batchCount = MutableStateFlow(runCatching { dir.listFiles { f -> f.isFile }?.size ?: 0 }.getOrDefault(0))
    val batchCount: StateFlow<Int> = _batchCount.asStateFlow()

    /**
     * Writes [json] as the next batch. Rejects batches exceeding [maxBytes] before writing or
     * evicting, and rolls back the new copy if directory listing or pruning fails.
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
            val lastSequence = maxExistingSequence()
            if (lastSequence >= MAX_SEQUENCE) {
                throw IOException("telemetry batch sequence exhausted ($MAX_SEQUENCE)")
            }
            val sequence = (lastSequence + 1).toString().padStart(10, '0')
            val target = File(dir, "$sequence-${safeId(id)}.json")
            writeAtomically(target, json)
            try {
                prune(keep = target)
                _batchCount.value = dir.listFiles { f -> f.isFile }?.size ?: 0
            } catch (e: IOException) {
                target.delete()
                throw e
            }
            target
        }

    fun list(): List<File> = synchronized(lock) { dir.listFiles { f -> f.isFile }?.sortedByDescending { it.name } ?: emptyList() }

    fun read(file: File): String = file.readText()

    /**
     * Deletes everything under [dir]; returns the entries whose deletion failed. A missing [dir]
     * is a successful no-op, while an existing [dir] that cannot be listed throws so callers do
     * not mistake leftover batches for a cleared directory.
     */
    fun deleteAll(): List<File> =
        synchronized(lock) {
            if (!dir.exists()) {
                _batchCount.value = 0
                return emptyList()
            }
            val entries = dir.listFiles() ?: throw IOException("failed to list telemetry directory: $dir")
            entries.filter { !it.deleteRecursively() }.also {
                _batchCount.value = dir.listFiles { f -> f.isFile }?.size ?: 0
            }
        }

    /** Deletes lowest-sequence files until the directory fits [maxBytes], never deleting [keep]. */
    private fun prune(keep: File) {
        val files = listDir(FileFilter { it.isFile }).sortedBy { it.name }
        var total = files.sumOf { it.length() }
        for (file in files) {
            if (total <= maxBytes) break
            if (file.name == keep.name) continue
            val bytes = file.length()
            if (file.delete()) total -= bytes
        }
        if (total > maxBytes) throw IOException("telemetry batches still exceed maxBytes ($maxBytes) after pruning")
    }

    private fun maxExistingSequence(): Long =
        listDir()
            .mapNotNull { SEQUENCE_PREFIX.find(it.name)?.groupValues?.get(1) }
            .maxOfOrNull { it.toLongOrNull() ?: Long.MAX_VALUE } ?: 0L

    private fun listDir(filter: FileFilter? = null): Array<File> =
        (if (filter == null) dir.listFiles() else dir.listFiles(filter))
            ?: throw IOException("failed to list telemetry directory: $dir")

    private fun safeId(id: String): String =
        id
            .map { if (it.isLetterOrDigit() || it == '-' || it == '_') it else '_' }
            .joinToString("")
            .trim('_')
            .take(80)
            .ifEmpty { "batch" }

    private companion object {
        const val MAX_SEQUENCE = 9_999_999_999L
        val SEQUENCE_PREFIX = Regex("^(\\d+)-")
        private val directoryLocks = ConcurrentHashMap<String, Any>()

        fun directoryLock(dir: File): Any {
            val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
            return directoryLocks.computeIfAbsent(key) { Any() }
        }
    }
}
