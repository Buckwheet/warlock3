package warlockfe.warlock3.compose

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * The adapter validates and snapshots the stored Lich MicroVM settings before a control-plane
 * request is built, so malformed or missing settings never reach the network.
 */
class LichVmSessionApiAdapterTest {
    @Test
    fun missingSettingsFailBeforeCreatingAnApi() =
        runTest {
            val adapter =
                LichVmSessionApiAdapter(
                    apiForBaseUrl = { error("no API should be created") },
                    controlTokenProvider = { null },
                    baseUrlProvider = { null },
                )
            assertFailsWith<LichVmConfigurationException> { adapter.createSession() }
        }

    @Test
    fun malformedUrlFailsBeforeCreatingAnApi() =
        runTest {
            val adapter =
                LichVmSessionApiAdapter(
                    apiForBaseUrl = { error("no API should be created") },
                    controlTokenProvider = { "control-token" },
                    baseUrlProvider = { "not a url" },
                )
            assertFailsWith<LichVmConfigurationException> { adapter.createSession() }
        }

    @Test
    fun remoteHttpUrlFailsBeforeCreatingAnApi() =
        runTest {
            val adapter =
                LichVmSessionApiAdapter(
                    apiForBaseUrl = { error("no API should be created") },
                    controlTokenProvider = { "control-token" },
                    baseUrlProvider = { "http://lich.example.com" },
                )
            assertFailsWith<LichVmConfigurationException> { adapter.createSession() }
        }
}
