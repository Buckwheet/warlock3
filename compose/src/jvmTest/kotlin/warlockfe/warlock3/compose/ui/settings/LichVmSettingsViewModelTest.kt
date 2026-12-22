package warlockfe.warlock3.compose.ui.settings

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.prefs.LichVmSettings
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class LichVmSettingsViewModelTest {
    private lateinit var dir: java.nio.file.Path
    private var activeContainer: AppContainer? = null
    private var containerJob: kotlinx.coroutines.CompletableJob? = null

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("lichvm-settings-vm-test")
    }

    @AfterTest
    fun tearDown() {
        kotlinx.coroutines.runBlocking {
            activeContainer?.close()
            kotlinx.coroutines.withTimeoutOrNull(1_000) {
                containerJob?.cancelAndJoin()
            }
        }
        activeContainer = null
        containerJob = null
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private suspend fun createContainer(dispatcher: kotlinx.coroutines.CoroutineDispatcher): AppContainer {
        val job = kotlinx.coroutines.SupervisorJob()
        containerJob = job
        return testAppContainer(
            dir,
            dispatcher,
            parentJob = job,
        ).also { activeContainer = it }
    }

    private fun viewModel(container: AppContainer): GeneralSettingsViewModel =
        container.settingsViewModelFactory.general(initialCharacter = null)

    @Test
    fun loadsSavedSettingsIntoTheDraftFields() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            container.clientSettings.saveLichVmSettings(
                LichVmSettings("https://lich.example.com/api", "saved-control-token"),
            )

            val viewModel = viewModel(container)

            assertEquals("https://lich.example.com/api", viewModel.lichVmBaseUrlState.text.toString())
            assertEquals("saved-control-token", viewModel.lichVmControlTokenState.text.toString())
            assertNull(viewModel.lichVmError)
            assertFalse(viewModel.lichVmSaved)
        }

    @Test
    fun loadsSavedUploadSettingsIntoTheDraft() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            container.clientSettings.saveLichVmSettings(
                LichVmSettings(
                    baseUrl = "https://lich.example.com",
                    controlToken = "saved-control-token",
                    uploadScripts = true,
                    uploadDatabase = false,
                    scriptsDirectoryOverride = "/local/scripts",
                    databasePathOverride = "/local/lich.db3",
                ),
            )

            val viewModel = viewModel(container)

            assertTrue(viewModel.lichVmUploadScripts)
            assertFalse(viewModel.lichVmUploadDatabase)
            assertEquals("/local/scripts", viewModel.lichVmScriptsDirectory)
            assertEquals("/local/lich.db3", viewModel.lichVmDatabasePath)
        }

    @Test
    fun savingPersistsUploadTogglesAndPaths() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            val viewModel = viewModel(container)
            viewModel.updateLichVmUploadScripts(true)
            viewModel.updateLichVmUploadDatabase(true)
            viewModel.updateLichVmScriptsDirectory("  /local/scripts  ")
            viewModel.updateLichVmDatabasePath(" /local/lich.db3 ")

            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertNull(viewModel.lichVmError)
            assertTrue(viewModel.lichVmSaved)
            assertEquals("/local/scripts", viewModel.lichVmScriptsDirectory)
            assertEquals("/local/lich.db3", viewModel.lichVmDatabasePath)
            assertEquals(
                LichVmSettings(
                    uploadScripts = true,
                    uploadDatabase = true,
                    scriptsDirectoryOverride = "/local/scripts",
                    databasePathOverride = "/local/lich.db3",
                ),
                container.clientSettings.getLichVmSettings(),
            )
        }

    @Test
    fun disablingUploadRetainsPathAndClearingRestoresDefault() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            val viewModel = viewModel(container)
            viewModel.updateLichVmUploadScripts(true)
            viewModel.updateLichVmScriptsDirectory("/local/scripts")
            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            viewModel.updateLichVmUploadScripts(false)
            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertFalse(viewModel.lichVmUploadScripts)
            assertEquals("/local/scripts", viewModel.lichVmScriptsDirectory)
            assertEquals(
                LichVmSettings(
                    uploadScripts = false,
                    scriptsDirectoryOverride = "/local/scripts",
                ),
                container.clientSettings.getLichVmSettings(),
            )

            viewModel.updateLichVmScriptsDirectory(null)
            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertEquals(null, viewModel.lichVmScriptsDirectory)
            assertEquals(
                LichVmSettings(uploadScripts = false, scriptsDirectoryOverride = null),
                container.clientSettings.getLichVmSettings(),
            )
        }

    @Test
    fun loadsAndSavesLocalLichLogsDirectory() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            container.clientSettings.saveLichVmSettings(
                LichVmSettings(
                    baseUrl = "https://lich.example.com",
                    controlToken = "saved-control-token",
                    lichLogsDir = "/local/lich/logs",
                ),
            )

            val viewModel = viewModel(container)
            assertEquals("/local/lich/logs", viewModel.lichVmLogsDirectoryState.text.toString())

            viewModel.updateLichVmLogsDirectory("  /other/lich/logs  ")
            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertTrue(viewModel.lichVmSaved)
            assertEquals("/other/lich/logs", viewModel.lichVmLogsDirectoryState.text.toString())
            assertEquals("/other/lich/logs", container.clientSettings.getLichVmSettings().lichLogsDir)

            viewModel.updateLichVmLogsDirectory(null)
            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertEquals("", viewModel.lichVmLogsDirectoryState.text.toString())
            assertEquals("", container.clientSettings.getLichVmSettings().lichLogsDir)
        }

    @Test
    fun rejectsSchemeUriForLocalLichLogsDirectory() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            container.clientSettings.saveLichVmSettings(
                LichVmSettings(
                    baseUrl = "https://lich.example.com",
                    controlToken = "saved-control-token",
                    lichLogsDir = "/local/lich/logs",
                ),
            )
            val viewModel = viewModel(container)
            viewModel.updateLichVmLogsDirectory("content://com.android.externalstorage.documents/tree/primary%3ALich")

            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertNotNull(viewModel.lichVmError)
            assertFalse(viewModel.lichVmSaved)
            assertEquals("/local/lich/logs", container.clientSettings.getLichVmSettings().lichLogsDir)
        }

    @Test
    fun savingNormalizesTheUrlAndPersistsBothValues() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            val viewModel = viewModel(container)
            viewModel.lichVmBaseUrlState.setTextAndPlaceCursorAtEnd("https://lich.example.com/api/")
            viewModel.lichVmControlTokenState.setTextAndPlaceCursorAtEnd("  new-control-token  ")

            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertNull(viewModel.lichVmError)
            assertTrue(viewModel.lichVmSaved)
            assertEquals("https://lich.example.com/api", viewModel.lichVmBaseUrlState.text.toString())
            assertEquals(
                LichVmSettings("https://lich.example.com/api", "new-control-token"),
                container.clientSettings.getLichVmSettings(),
            )
        }

    @Test
    fun malformedUrlShowsErrorAndDoesNotPersist() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            container.clientSettings.saveLichVmSettings(
                LichVmSettings("https://lich.example.com", "saved-control-token"),
            )
            val viewModel = viewModel(container)
            viewModel.lichVmBaseUrlState.setTextAndPlaceCursorAtEnd("http://remote.example.com")
            viewModel.lichVmControlTokenState.setTextAndPlaceCursorAtEnd("other-token")

            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertNotNull(viewModel.lichVmError)
            assertFalse(viewModel.lichVmSaved)
            assertEquals(
                LichVmSettings("https://lich.example.com", "saved-control-token"),
                container.clientSettings.getLichVmSettings(),
            )
        }

    @Test
    fun changingOriginClearsTokenUntilTheUserReentersIt() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            container.clientSettings.saveLichVmSettings(
                LichVmSettings("https://one.example.com", "saved-control-token"),
            )
            val viewModel = viewModel(container)
            viewModel.lichVmBaseUrlState.setTextAndPlaceCursorAtEnd("https://two.example.com")
            viewModel.lichVmControlTokenState.setTextAndPlaceCursorAtEnd("saved-control-token")

            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertNotNull(viewModel.lichVmError)
            assertFalse(viewModel.lichVmSaved)
            assertEquals("", viewModel.lichVmControlTokenState.text.toString())
            assertEquals("", container.clientSettings.getLichVmSettings().controlToken)

            viewModel.lichVmControlTokenState.setTextAndPlaceCursorAtEnd("new-control-token")
            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertNull(viewModel.lichVmError)
            assertTrue(viewModel.lichVmSaved)
            assertEquals(
                LichVmSettings("https://two.example.com", "new-control-token"),
                container.clientSettings.getLichVmSettings(),
            )
        }

    @Test
    fun clearingUrlThenSavingNewUrlWithoutTokenEditsDoesNotReuseToken() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            container.clientSettings.saveLichVmSettings(
                LichVmSettings("https://one.example.com", "saved-control-token"),
            )
            val viewModel = viewModel(container)

            // Clear only the URL; the masked token field still holds the old token untouched.
            viewModel.lichVmBaseUrlState.setTextAndPlaceCursorAtEnd("")
            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertNull(viewModel.lichVmError)
            assertTrue(viewModel.lichVmSaved)
            assertEquals("", viewModel.lichVmControlTokenState.text.toString())
            assertEquals(LichVmSettings(), container.clientSettings.getLichVmSettings())

            // Enter a new URL, still without touching the token field.
            viewModel.lichVmBaseUrlState.setTextAndPlaceCursorAtEnd("https://two.example.com")
            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertNull(viewModel.lichVmError)
            assertTrue(viewModel.lichVmSaved)
            assertEquals("", viewModel.lichVmControlTokenState.text.toString())
            assertEquals(
                LichVmSettings("https://two.example.com", ""),
                container.clientSettings.getLichVmSettings(),
            )
        }

    @Test
    fun hostlessUrlWithPortShowsErrorAndDoesNotPersist() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            container.clientSettings.saveLichVmSettings(
                LichVmSettings("https://lich.example.com", "saved-control-token"),
            )
            val viewModel = viewModel(container)
            viewModel.lichVmBaseUrlState.setTextAndPlaceCursorAtEnd("http://:8080")
            viewModel.lichVmControlTokenState.setTextAndPlaceCursorAtEnd("other-token")

            viewModel.saveLichVmSettings()
            advanceUntilIdle()

            assertNotNull(viewModel.lichVmError)
            assertFalse(viewModel.lichVmSaved)
            assertEquals(
                LichVmSettings("https://lich.example.com", "saved-control-token"),
                container.clientSettings.getLichVmSettings(),
            )
        }

    @Test
    fun twoSettingsDraftsDoNotSendOldTokenToNewOriginAfterRotation() =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val container = createContainer(StandardTestDispatcher(testScheduler))
            container.clientSettings.saveLichVmSettings(
                LichVmSettings("https://one.example.com", "old-control-token"),
            )

            val firstWindow = viewModel(container)
            val secondWindow = viewModel(container)

            firstWindow.lichVmControlTokenState.setTextAndPlaceCursorAtEnd("rotated-control-token")
            firstWindow.saveLichVmSettings()
            advanceUntilIdle()

            assertNull(firstWindow.lichVmError)
            assertTrue(firstWindow.lichVmSaved)
            assertEquals("rotated-control-token", container.clientSettings.getLichVmSettings().controlToken)

            // Second window still holds the old masked token; changing only the URL must clear it.
            secondWindow.lichVmBaseUrlState.setTextAndPlaceCursorAtEnd("https://two.example.com")
            secondWindow.saveLichVmSettings()
            advanceUntilIdle()

            assertNotNull(secondWindow.lichVmError)
            assertFalse(secondWindow.lichVmSaved)
            assertEquals("", secondWindow.lichVmControlTokenState.text.toString())
            assertEquals(
                LichVmSettings("https://two.example.com", ""),
                container.clientSettings.getLichVmSettings(),
            )

            secondWindow.lichVmControlTokenState.setTextAndPlaceCursorAtEnd("two-control-token")
            secondWindow.saveLichVmSettings()
            advanceUntilIdle()

            assertNull(secondWindow.lichVmError)
            assertTrue(secondWindow.lichVmSaved)
            assertEquals(
                LichVmSettings("https://two.example.com", "two-control-token"),
                container.clientSettings.getLichVmSettings(),
            )
        }
}
