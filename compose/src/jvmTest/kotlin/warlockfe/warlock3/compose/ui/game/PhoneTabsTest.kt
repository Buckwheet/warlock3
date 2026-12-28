package warlockfe.warlock3.compose.ui.game

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.prefs.dao.CharacterSettingDao
import warlockfe.warlock3.core.prefs.models.CharacterSettingEntity
import warlockfe.warlock3.core.prefs.repositories.CharacterSettingsRepository
import warlockfe.warlock3.core.window.WindowInfo
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowType
import warlockfe.warlock3.wrayth.util.TIMERS_WINDOW
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The phone's tab strip and the Timers window: its description is always available so a saved
 * layout can restore it, but only a game open (or a saved phone tab) puts it on the strip, and a
 * tab the user dismissed stays dismissed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneTabsTest {
    private lateinit var dir: java.nio.file.Path
    private lateinit var settings: CharacterSettingsRepository

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("phone-tabs-test")
        settings =
            CharacterSettingsRepository(
                InMemoryCharacterSettingDao(),
                CharacterConfigStore(dir.resolve("config").toString(), SystemFileSystem),
                SettingsProblems(dir.toString()),
            )
    }

    @AfterTest
    fun tearDown() {
        deleteTestDir(dir)
    }

    private fun window(
        name: String,
        title: String = name,
        location: WindowLocation = WindowLocation.CENTER,
    ) = WindowInfo(
        name = name,
        title = title,
        subtitle = null,
        windowType = WindowType.PANEL,
        showTimestamps = false,
        backgroundImage = null,
        location = location,
    )

    private val main = window(MAIN_WINDOW_NAME, title = "Story")
    private val timers = window(TIMERS_WINDOW, title = "Timers", location = WindowLocation.RIGHT)

    private suspend fun TestScope.withTabs(
        tabbable: MutableStateFlow<List<WindowInfo>>,
        characterId: MutableStateFlow<String?> = MutableStateFlow(CHARACTER),
        block: suspend (PhoneTabs) -> Unit,
    ) {
        val job = Job()
        try {
            block(
                PhoneTabs(
                    characterId = characterId,
                    characterSettingsRepository = settings,
                    tabbableWindows = tabbable,
                    scope = CoroutineScope(StandardTestDispatcher(testScheduler) + job),
                ),
            )
        } finally {
            job.cancel()
        }
    }

    @Test
    fun aQuietNonGemStoneLoginDoesNotShowTimersUntilItOpens() =
        runTest {
            val tabbable = MutableStateFlow(listOf(main, timers))
            withTabs(tabbable) { tabs ->
                advanceUntilIdle()

                assertFalse(TIMERS_WINDOW in tabs.tabs.value, "an announcement alone must not add the Timers tab")

                tabs.open(TIMERS_WINDOW)
                advanceUntilIdle()
                assertTrue(TIMERS_WINDOW in tabs.tabs.value, "the first pulse opens the Timers tab")
            }
        }

    @Test
    fun aGameOpenAddsTimersToAnExplicitStripThatOmitsIt() =
        runTest {
            settings.save(CHARACTER, PHONE_TAB_ORDER_KEY, encodePhoneTabOrder(listOf(MAIN_WINDOW_NAME)))
            val tabbable = MutableStateFlow(listOf(main, timers))
            withTabs(tabbable) { tabs ->
                advanceUntilIdle()
                assertEquals(listOf(MAIN_WINDOW_NAME), tabs.tabs.value)

                tabs.open(TIMERS_WINDOW)
                advanceUntilIdle()
                assertTrue(TIMERS_WINDOW in tabs.tabs.value, "the game's open adds the tab despite the explicit strip")

                tabs.flush()
                withTabs(tabbable) { nextSession ->
                    advanceUntilIdle()
                    assertTrue(TIMERS_WINDOW in nextSession.tabs.value, "the added tab is saved to the explicit strip")
                }
            }
        }

    @Test
    fun aPreviouslyDismissedTimersTabIsNotReopenedByTheGame() =
        runTest {
            settings.save(CHARACTER, PHONE_TAB_ORDER_KEY, encodePhoneTabOrder(listOf(MAIN_WINDOW_NAME)))
            val tabbable = MutableStateFlow(listOf(main, timers))
            withTabs(tabbable) { tabs ->
                advanceUntilIdle()
                tabs.open(TIMERS_WINDOW)
                advanceUntilIdle()
                assertTrue(TIMERS_WINDOW in tabs.tabs.value)

                tabs.remove(TIMERS_WINDOW)
                advanceUntilIdle()
                tabs.flush()
                assertFalse(TIMERS_WINDOW in tabs.tabs.value)

                withTabs(tabbable) { nextSession ->
                    advanceUntilIdle()
                    nextSession.open(TIMERS_WINDOW)
                    advanceUntilIdle()
                    assertFalse(TIMERS_WINDOW in nextSession.tabs.value, "a dismissed tab stays dismissed when the game opens it")

                    nextSession.add(TIMERS_WINDOW)
                    advanceUntilIdle()
                    assertTrue(TIMERS_WINDOW in nextSession.tabs.value, "the rail can add the dismissed window back")
                }
            }
        }

    @Test
    fun anEarlyGameOpenBeforeMetadataAndSettingsReadyOpensTimersWithoutASecondEvent() =
        runTest {
            settings.save(CHARACTER, PHONE_TAB_ORDER_KEY, encodePhoneTabOrder(listOf(MAIN_WINDOW_NAME)))
            val tabbable = MutableStateFlow<List<WindowInfo>>(emptyList())
            val characterId = MutableStateFlow<String?>(null)
            withTabs(tabbable, characterId) { tabs ->
                tabs.open(TIMERS_WINDOW)
                advanceUntilIdle()
                assertEquals(listOf(MAIN_WINDOW_NAME), tabs.tabs.value)

                characterId.value = CHARACTER
                tabbable.value = listOf(main, timers)
                advanceUntilIdle()

                assertTrue(
                    TIMERS_WINDOW in tabs.tabs.value,
                    "a one-shot open before metadata and settings load must still open the tab",
                )

                tabs.flush()
                withTabs(tabbable) { nextSession ->
                    advanceUntilIdle()
                    assertTrue(
                        TIMERS_WINDOW in nextSession.tabs.value,
                        "the delayed open is still persisted to an explicit strip",
                    )
                }
            }
        }

    @Test
    fun anEarlyGameOpenRespectsSavedDismissalOnceLoaded() =
        runTest {
            settings.save(CHARACTER, PHONE_TAB_ORDER_KEY, encodePhoneTabOrder(listOf(MAIN_WINDOW_NAME)))
            settings.save(CHARACTER, PHONE_TAB_DISMISSED_KEY, encodeDismissedPhoneTabs(setOf(TIMERS_WINDOW)))
            val tabbable = MutableStateFlow<List<WindowInfo>>(emptyList())
            val characterId = MutableStateFlow<String?>(null)
            withTabs(tabbable, characterId) { tabs ->
                tabs.open(TIMERS_WINDOW)
                advanceUntilIdle()

                characterId.value = CHARACTER
                tabbable.value = listOf(main, timers)
                advanceUntilIdle()

                assertFalse(
                    TIMERS_WINDOW in tabs.tabs.value,
                    "a dismissed tab must stay closed even when open() arrives before dismissal loads",
                )
                assertEquals(
                    encodePhoneTabOrder(listOf(MAIN_WINDOW_NAME)),
                    settings.get(CHARACTER, PHONE_TAB_ORDER_KEY),
                    "the dismissed tab must not be written into the saved explicit order",
                )
            }
        }

    private class InMemoryCharacterSettingDao : CharacterSettingDao {
        private val rows = MutableStateFlow<Map<Pair<String, String>, String>>(emptyMap())

        override suspend fun getByKey(
            key: String,
            characterId: String,
        ): String? = rows.value[characterId to key]

        override fun observeByKey(
            key: String,
            characterId: String,
        ): Flow<String?> = rows.map { it[characterId to key] }

        override suspend fun getByCharacter(characterId: String): List<CharacterSettingEntity> =
            rows.value
                .filterKeys { it.first == characterId }
                .map { (key, value) -> CharacterSettingEntity(characterId = key.first, key = key.second, value = value) }

        override suspend fun save(characterSetting: CharacterSettingEntity) {
            rows.value += (characterSetting.characterId to characterSetting.key) to characterSetting.value
        }

        override suspend fun insertIfAbsent(characterSetting: CharacterSettingEntity): Long {
            val key = characterSetting.characterId to characterSetting.key
            if (key in rows.value) return -1L
            rows.value += key to characterSetting.value
            return 1L
        }

        override suspend fun updateIfMatches(
            characterId: String,
            key: String,
            expected: String,
            value: String,
        ): Int {
            if (rows.value[characterId to key] != expected) return 0
            rows.value += (characterId to key) to value
            return 1
        }

        override suspend fun delete(
            key: String,
            characterId: String,
        ) {
            rows.value = rows.value - (characterId to key)
        }

        override suspend fun deleteByCharacter(characterId: String) {
            rows.value = rows.value.filterKeys { it.first != characterId }
        }
    }

    private companion object {
        const val CHARACTER = "dr:grhim"
    }
}
