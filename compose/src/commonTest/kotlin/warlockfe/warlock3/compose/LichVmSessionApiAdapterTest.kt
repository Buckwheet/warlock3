package warlockfe.warlock3.compose

import kotlinx.coroutines.test.runTest
import warlockfe.warlock3.core.prefs.LichVmSettings
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The adapter validates the Lich MicroVM settings snapshot it is given before a control-plane
 * request is built, so malformed or missing settings never reach the network.
 */
class LichVmSessionApiAdapterTest {
    private fun adapter() = LichVmSessionApiAdapter(apiForBaseUrl = { error("no API should be created") })

    @Test
    fun missingSettingsFailBeforeCreatingAnApi() =
        runTest {
            assertFailsWith<LichVmConfigurationException> { adapter().createSession(LichVmSettings()) }
        }

    @Test
    fun malformedUrlFailsBeforeCreatingAnApi() =
        runTest {
            val settings = LichVmSettings(baseUrl = "not a url", controlToken = "control-token")
            assertFailsWith<LichVmConfigurationException> { adapter().createSession(settings) }
        }

    @Test
    fun remoteHttpUrlFailsBeforeCreatingAnApi() =
        runTest {
            val settings = LichVmSettings(baseUrl = "http://lich.example.com", controlToken = "control-token")
            assertFailsWith<LichVmConfigurationException> { adapter().createSession(settings) }
        }

    @Test
    fun hostlessUrlWithPortFailsBeforeCreatingAnApi() =
        runTest {
            assertFailsWith<LichVmConfigurationException> {
                adapter().createSession(LichVmSettings(baseUrl = "http://:8080", controlToken = "control-token"))
            }
            assertFailsWith<LichVmConfigurationException> {
                adapter().createSession(LichVmSettings(baseUrl = "https://:8443", controlToken = "control-token"))
            }
        }
}
