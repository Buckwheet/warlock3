package warlockfe.warlock3.app

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** #273: the docs say correctly what is sent — the event names in docs/telemetry.md match the code. */
class TelemetryEventNamesTest {
    /** Every event name this code sends to PostHog, found in the sources themselves. */
    private fun codeEventNames(): Set<String> {
        val client = File("src/main/kotlin/warlockfe/warlock3/app/PostHogTelemetryClient.kt").readText()
        val names = Regex("""enqueueEvent\(\s*"([a-z_]+)\"""").findAll(client).map { it.groupValues[1] }.toSet()
        assertTrue(names.containsAll(listOf("interaction_summary", "spike_summary", "window_frame_metrics")), "the client source moved")
        val bugReport = Regex("""POSTHOG_BUG_REPORT_EVENT = "([a-z_]+)\"""").find(client)?.groupValues?.get(1)
        assertTrue(bugReport != null, "the bug report event constant moved")
        // The crash reporter builds its $exception payload itself (compose module, own sender).
        val crash = File("../compose/src/commonJvmAndroidMain/kotlin/warlockfe/warlock3/compose/util/SentryCrashReporter.kt").readText()
        assertTrue(crash.contains("\$exception"), "the crash reporter no longer sends \$exception")
        return names + checkNotNull(bugReport) + "\$exception"
    }

    /** The event names the docs list, in their own section. */
    private fun docEventNames(): Set<String> {
        val text = File("../docs/telemetry.md").readText()
        val start = text.indexOf("## Events we send")
        assertTrue(start >= 0, "docs/telemetry.md has no Events we send section")
        val rest = text.substring(start)
        val section = rest.substringAfter('\n').substringBefore("\n## ")
        return Regex("`([^`]+)`")
            .findAll(section)
            .map { it.groupValues[1] }
            .filter { it == "\$exception" || it.matches(Regex("[a-z_]+")) }
            .toSet()
    }

    @Test
    fun `the docs list every event the code sends`() {
        assertEquals(emptySet(), codeEventNames() - docEventNames(), "docs/telemetry.md is missing events")
    }

    @Test
    fun `the docs list no event the code does not send`() {
        assertEquals(emptySet(), docEventNames() - codeEventNames(), "docs/telemetry.md lists events the code does not send")
    }
}
