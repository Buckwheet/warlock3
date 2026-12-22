package warlockfe.warlock3.compose.ui.dashboard

import warlockfe.warlock3.core.sge.ConnectionProtocol
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.StoredConnection
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

private fun sge(id: String) =
    StoredConnection(
        id = id,
        name = id.uppercase(),
        username = "acct",
        password = "pw",
        character = "char-$id",
        code = "C",
        proxySettings = ConnectionProxySettings.NONE,
    )

class MultiLaunchCheckboxTest {
    @Test
    fun `a play net connection shows the checkbox`() {
        assertTrue(showsMultiLaunchCheckbox(sge("a")))
    }

    @Test
    fun `a MUD Mobile connection shows no checkbox`() {
        val connection = sge("a").copy(mudMobile = true)
        assertFalse(showsMultiLaunchCheckbox(connection))
    }

    @Test
    fun `a Lich VM connection shows no checkbox`() {
        val connection = sge("a").copy(lichVm = true)
        assertFalse(showsMultiLaunchCheckbox(connection))
    }

    @Test
    fun `a telnet connection with a host and port shows no checkbox`() {
        val connection = sge("a").copy(protocol = ConnectionProtocol.TELNET, host = "h", port = 4000)
        assertFalse(showsMultiLaunchCheckbox(connection))
    }

    @Test
    fun `a telnet connection with no host or port shows no checkbox`() {
        val connection = sge("a").copy(protocol = ConnectionProtocol.TELNET, host = null, port = null)
        assertFalse(showsMultiLaunchCheckbox(connection))
    }

    @Test
    fun `a connection that is neither telnet nor MUD Mobile, with no password, still shows the checkbox`() {
        val connection = sge("a").copy(password = null)
        assertTrue(showsMultiLaunchCheckbox(connection))
    }
}
