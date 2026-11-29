package warlockfe.warlock3.app

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardOpenOption

internal class TelemetryJsonlStream(
    val file: File,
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
        Files.write(file.toPath(), bytes, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        lastSeq = seq
        return seq
    }
}
