package warlockfe.warlock3.app

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption

internal const val MAX_STREAM_BYTES = 8L * 1024 * 1024
internal const val KEPT_ROTATIONS = 3

internal class TelemetryJsonlStream(
    val file: File,
    private val maxBytes: Long = MAX_STREAM_BYTES,
    private val keptRotations: Int = KEPT_ROTATIONS,
) {
    /** Last seq written in the current run; 0 before the first record. */
    var lastSeq: Long = 0L
        private set

    /** A new run starts again at seq 1. The caller changes runId in the header. */
    fun resetSeq() {
        lastSeq = 0L
    }

    /** Called only from the telemetry writer thread. [line] receives the seq this record gets. Returns that seq. */
    fun append(line: (seq: Long) -> String): Long {
        val seq = lastSeq + 1
        file.absoluteFile.parentFile?.mkdirs()
        val bytes = (line(seq) + "\n").toByteArray(Charsets.UTF_8)
        if (file.exists() && file.length() + bytes.size > maxBytes) rotate()
        Files.write(file.toPath(), bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        lastSeq = seq
        return seq
    }

    private fun rotate() {
        // Shift .2 -> .3, .1 -> .2, current -> .1; the oldest (.keep) is replaced by the shift.
        for (i in keptRotations - 1 downTo 1) rotatedName(i).let { if (it.exists()) move(it, rotatedName(i + 1)) }
        move(file, rotatedName(1))
    }

    private fun rotatedName(i: Int) = File(file.path + ".$i")

    private fun move(
        from: File,
        to: File,
    ) = Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
}
