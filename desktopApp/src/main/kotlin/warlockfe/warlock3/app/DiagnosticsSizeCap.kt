package warlockfe.warlock3.app

import java.io.File

/**
 * Bundles are the directories directly under [diagDir]. Bundle names start with a zero-padded
 * epoch ms, so name order is age order. Loose files are neither counted nor deleted.
 * Returns the names deleted, oldest first.
 */
internal fun enforceDiagnosticsCap(
    diagDir: File,
    maxBytes: Long = AlertThresholds.DIAG_DIR_MAX_BYTES,
): List<String> {
    val bundles = diagDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name } ?: return emptyList()
    var total = bundles.sumOf { it.sizeBytes() }
    val deleted = ArrayList<String>()
    for (bundle in bundles) {
        if (total <= maxBytes) break
        total -= bundle.sizeBytes()
        bundle.deleteRecursively()
        deleted += bundle.name
    }
    return deleted
}

private fun File.sizeBytes(): Long = walkTopDown().filter { it.isFile }.sumOf { it.length() }
