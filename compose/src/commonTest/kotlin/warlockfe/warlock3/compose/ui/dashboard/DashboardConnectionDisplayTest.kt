package warlockfe.warlock3.compose.ui.dashboard

import warlockfe.warlock3.core.sge.ConnectionProtocol
import warlockfe.warlock3.core.sge.ConnectionProxySettings
import warlockfe.warlock3.core.sge.StoredConnection
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

private fun connection(
    id: String = "gs3:test",
    lichVm: Boolean = false,
    mudMobile: Boolean = false,
    proxyEnabled: Boolean = false,
    protocol: ConnectionProtocol = ConnectionProtocol.SGE,
) = StoredConnection(
    id = id,
    name = id,
    username = "acct",
    password = "pw",
    character = "Test",
    code = "GS3",
    proxySettings =
        if (proxyEnabled) {
            ConnectionProxySettings(enabled = true, launchCommand = "lich", host = "localhost", port = "1000")
        } else {
            ConnectionProxySettings.NONE
        },
    mudMobile = mudMobile,
    lichVm = lichVm,
    protocol = protocol,
    host = if (protocol == ConnectionProtocol.TELNET) "mud.example.com" else null,
    port = if (protocol == ConnectionProtocol.TELNET) 4000 else null,
)

class DashboardConnectionDisplayTest {
    @Test
    fun directConnectionSublineIsUnchanged() {
        assertEquals("GS3", connectionSubline(connection()))
    }

    @Test
    fun lichVmConnectionShowsLichMicroVm() {
        assertEquals("GS3 \u00b7 Lich MicroVM", connectionSubline(connection(lichVm = true)))
    }

    @Test
    fun mudMobileConnectionSublineIsUnchanged() {
        assertEquals("GS3 \u00b7 MUD Mobile", connectionSubline(connection(mudMobile = true)))
    }

    @Test
    fun proxyConnectionSublineIsUnchanged() {
        assertEquals("GS3 \u00b7 Lich proxy", connectionSubline(connection(proxyEnabled = true)))
    }

    @Test
    fun telnetConnectionSublineIsUnchanged() {
        val telnet = connection(protocol = ConnectionProtocol.TELNET)
        assertEquals("mud.example.com:4000 \u00b7 Telnet", connectionSubline(telnet))
    }

    @Test
    fun validConnectionModesHaveNoConflict() {
        assertNull(connectionModeConflict(connection()))
        assertNull(connectionModeConflict(connection(lichVm = true)))
        assertNull(connectionModeConflict(connection(mudMobile = true)))
        assertNull(connectionModeConflict(connection(proxyEnabled = true)))
    }

    @Test
    fun conflictingLichVmAndMudMobileIsReported() {
        val conflict = connectionModeConflict(connection(lichVm = true, mudMobile = true))
        assertNotNull(conflict)
        assertEquals(true, conflict.contains("MUD Mobile") && conflict.contains("Lich MicroVM"))
    }

    @Test
    fun conflictingLichVmAndProxyIsReported() {
        val conflict = connectionModeConflict(connection(lichVm = true, proxyEnabled = true))
        assertNotNull(conflict)
        assertEquals(true, conflict.contains("proxy") && conflict.contains("Lich MicroVM"))
    }

    @Test
    fun conflictingLichVmAndTelnetIsReported() {
        val conflict = connectionModeConflict(connection(lichVm = true, protocol = ConnectionProtocol.TELNET))
        assertNotNull(conflict)
    }
}
