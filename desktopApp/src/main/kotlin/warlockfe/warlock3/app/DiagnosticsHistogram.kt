package warlockfe.warlock3.app

import java.lang.management.ManagementFactory
import javax.management.ObjectName

/** Raw HotSpot class histogram text, or null when this runtime cannot provide it. */
internal fun interface HistogramSource {
    fun read(): String?
}

private val HISTOGRAM_ROW = Regex("""\s*\d+:\s+(\d+)\s+(\d+)\s+(.+?)\s*""")

/** "instances bytes class" for each row, first [top] rows in the order HotSpot printed them. Header, rule and Total lines do not match. */
internal fun parseClassHistogram(
    text: String,
    top: Int = AlertThresholds.DIAG_CLASS_TOP,
): List<String> =
    text
        .lineSequence()
        .mapNotNull { HISTOGRAM_ROW.matchEntire(it)?.destructured }
        .take(top)
        .map { (instances, bytes, name) -> "$instances $bytes $name" }
        .toList()

internal fun jdkHistogramSource(): HistogramSource =
    HistogramSource {
        runCatching {
            val server = ManagementFactory.getPlatformMBeanServer()
            server.invoke(
                ObjectName("com.sun.management:type=DiagnosticCommand"),
                "gcClassHistogram",
                arrayOf<Any>(arrayOf<String>()),
                arrayOf("[Ljava.lang.String;"),
            ) as String
        }.getOrNull()
    }
