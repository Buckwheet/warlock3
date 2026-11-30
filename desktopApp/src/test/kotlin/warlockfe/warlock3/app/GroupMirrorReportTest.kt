package warlockfe.warlock3.app

import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse

class GroupMirrorReportTest {
    @Test
    fun theReportHasAGroupMirrorSectionWithTheNumbers() {
        val report =
            PerformanceMonitor(
                groupMirror = {
                    GroupMirrorReport(GroupMirrorStat(true, 2, 1, 2), 5, mapOf("Bob" to 3L))
                },
            ).formatReport()
        assertContains(report, "Group mirror:")
        assertContains(report, "liveSiblings=2")
        assertContains(report, "mirrorRecompositions=5")
        assertContains(report, "Bob")
    }

    @Test
    fun noDataPrintsNoDataYetAndNoNumbers() {
        val report = PerformanceMonitor(groupMirror = { null }).formatReport()
        assertContains(report, "no data yet")
        assertFalse(report.contains("liveSiblings="))
    }

    @Test
    fun noLeaderPrintsZerosAndFalseNotBlanks() {
        val report =
            PerformanceMonitor(
                groupMirror = {
                    GroupMirrorReport(GroupMirrorStat(false, 0, 0, 0), 0, emptyMap())
                },
            ).formatReport()
        assertContains(report, "leaderPresent=false")
        assertContains(report, "liveSiblings=0")
    }

    @Test
    fun theExistingReportLinesAreUnchanged() {
        val report = PerformanceMonitor().formatReport()
        assertContains(report, "Stalls (0):")
        assertContains(report, "Feed / Parse reports (0) / stalls (0):")
    }
}
