package warlockfe.warlock3.compose.ui.dashboard

import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.StoredConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun sge(
    id: String,
    password: String? = "pw",
) = StoredConnection(
    id = id,
    name = id.uppercase(),
    username = "acct",
    password = password,
    character = "char-$id",
    code = "C",
    proxySettings = ConnectionProxySettings.NONE,
)

class MultiLaunchPlannerTest {
    @Test
    fun `launches follow the list order, not the order the ids were ticked`() {
        val a = sge("a")
        val b = sge("b")
        val c = sge("c")
        val plan = planMultiLaunch(listOf(a, b, c), setOf("c", "a"), emptySet())
        assertEquals(listOf("a", "c"), plan.launches.map { it.id })
        assertFalse(plan.launches.any { it.id == "b" })
    }

    @Test
    fun `an unticked row never launches and is not listed as skipped`() {
        val a = sge("a")
        val b = sge("b")
        val plan = planMultiLaunch(listOf(a, b), setOf("a"), emptySet())
        assertEquals(listOf("a"), plan.launches.map { it.id })
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun `an already connected character is skipped with ALREADY_CONNECTED`() {
        val a = sge("a")
        val b = sge("b")
        val plan = planMultiLaunch(listOf(a, b), setOf("a", "b"), setOf("a"))
        assertEquals(listOf("b"), plan.launches.map { it.id })
        assertEquals(listOf(SkippedLaunch(a, MultiLaunchSkip.ALREADY_CONNECTED)), plan.skipped)
        assertFalse(plan.launches.any { it.id == "a" })
    }

    @Test
    fun `a selected connection with no stored password is skipped with NEEDS_PASSWORD`() {
        val a = sge("a", password = null)
        val b = sge("b", password = "   ")
        val plan = planMultiLaunch(listOf(a, b), setOf("a", "b"), emptySet())
        assertTrue(plan.launches.isEmpty())
        assertEquals(
            listOf(
                SkippedLaunch(a, MultiLaunchSkip.NEEDS_PASSWORD),
                SkippedLaunch(b, MultiLaunchSkip.NEEDS_PASSWORD),
            ),
            plan.skipped,
        )
    }

    @Test
    fun `already connected wins over needs password`() {
        val a = sge("a", password = null)
        val plan = planMultiLaunch(listOf(a), setOf("a"), setOf("a"))
        assertEquals(listOf(SkippedLaunch(a, MultiLaunchSkip.ALREADY_CONNECTED)), plan.skipped)
    }

    @Test
    fun `an empty selection plans nothing`() {
        val plan = planMultiLaunch(listOf(sge("a"), sge("b")), emptySet(), emptySet())
        assertTrue(plan.launches.isEmpty())
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun `a selected id that is not in the list is ignored`() {
        val plan = planMultiLaunch(listOf(sge("a")), setOf("zz"), emptySet())
        assertTrue(plan.launches.isEmpty())
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun `a selected connection switched to Lich MicroVM is not launched`() {
        val a = sge("a").copy(lichVm = true)
        val b = sge("b")
        val plan = planMultiLaunch(listOf(a, b), setOf("a", "b"), emptySet())
        assertEquals(listOf("b"), plan.launches.map { it.id })
        assertTrue(plan.skipped.isEmpty())
    }

    @Test
    fun `a non-blank password and not connected is launched`() {
        val a = sge("a", password = "x")
        val plan = planMultiLaunch(listOf(a), setOf("a"), emptySet())
        assertEquals(listOf("a"), plan.launches.map { it.id })
        assertTrue(plan.skipped.isEmpty())
    }
}
