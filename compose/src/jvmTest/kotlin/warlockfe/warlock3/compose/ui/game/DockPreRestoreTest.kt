package warlockfe.warlock3.compose.ui.game

import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.v2.runComposeUiTest
import com.seanproctor.docking.model.AnchorId
import com.seanproctor.docking.model.DockRegion
import com.seanproctor.docking.model.DockableId
import com.seanproctor.docking.model.DockableOptions
import com.seanproctor.docking.persistence.DockingPersistence
import com.seanproctor.docking.persistence.PersistedApplicationLayout
import com.seanproctor.docking.persistence.captureLayout
import com.seanproctor.docking.state.DockState
import com.seanproctor.docking.state.DockTarget
import com.seanproctor.docking.state.DockableSpec
import com.seanproctor.docking.ui.platformDockCapabilities
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.core.prefs.SettingsProblems
import warlockfe.warlock3.core.prefs.config.CharacterConfigStore
import warlockfe.warlock3.core.prefs.dao.CharacterSettingDao
import warlockfe.warlock3.core.prefs.dao.WindowSettingsDao
import warlockfe.warlock3.core.prefs.models.CharacterSettingEntity
import warlockfe.warlock3.core.prefs.models.WindowSettingsEntity
import warlockfe.warlock3.core.prefs.repositories.CharacterSettingsRepository
import warlockfe.warlock3.core.prefs.repositories.WindowSettingsRepository
import warlockfe.warlock3.core.window.WindowLocation
import warlockfe.warlock3.core.window.WindowRegistry
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A tab remounting while its connection stays up must draw the arrangement it left on the first
 * frame. Everything the restore needs is already in memory - the character's windows were restored
 * in the earlier mount, and the tab group kept the layout - so the composition that creates the
 * [DockState] applies it synchronously, before any effect has run.
 *
 * The three inputs to that decision are covered one at a time: with any of them missing the
 * synchronous pass must not run and the async restore in the effect takes over, exactly as it does
 * on a first mount.
 */
@OptIn(ExperimentalTestApi::class)
class DockPreRestoreTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("dock-pre-restore-test")
        Dispatchers.setMain(Dispatchers.Unconfined)
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    /**
     * Starts a connected view model over [dir]'s own database, like a tab that was opened once
     * already; [_withRestoredRoom] then takes it through its own window restore.
     */
    private class Session(
        val container: AppContainer,
        val client: FakeWarlockClient,
        val viewModel: GameViewModel,
    ) {
        fun close() {
            runBlocking { viewModel.close() }
            container.externalScope.coroutineContext[Job]?.cancel()
        }
    }

    private suspend fun startSession(): Session {
        val container = testAppContainer(dir, Dispatchers.IO)
        val windowRegistry = container.windowRegistryFactory.create()
        val client = FakeWarlockClient(windowRegistry)
        val gameState = GameState()
        container.gameViewModelFactory.start(
            connection = GameConnection(client, windowRegistry, key = "key", reconnect = null),
            gameState = gameState,
        )
        return Session(
            container = container,
            client = client,
            viewModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel,
        )
    }

    /** Saves [ROOM] open, identifies the character, and waits for the earlier mount's restore. */
    private suspend fun Session.restoreRoom() {
        container.windowSettingRepository.openWindow(CHARACTER, ROOM)
        client.characterId.value = CHARACTER
        awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
        awaitWithin("the restored window never reached the dock's list") {
            viewModel.windowUiStates.value.any { it.name == ROOM }
        }
    }

    /** Polls a non-compose state past its asynchronous update, on the real dispatchers it runs on. */
    private fun awaitWithin(
        description: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.currentTimeMillis() + 15_000
        while (!condition() && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue(condition(), description)
    }

    /** The arrangement a previous mount left: [docked] placed in [region] beside main. */
    private fun cachedRoomArrangement(
        viewModel: GameViewModel,
        docked: String = ROOM,
        region: DockRegion = DockRegion.East,
        mirrors: List<OpenGameWindow> = emptyList(),
    ): PersistedApplicationLayout {
        val state = DockState(initialLayout = gameDockLayout())
        val open = openGameWindows(viewModel.mainWindowUiState.value, viewModel.windowUiStates.value, mirrors)
        reconcile(state, open, register(state), DockSpotMemory(), NoMirrorOrder)
        state.dock(DockableId(docked), DockTarget.OnDockable(DockableId(MAIN_WINDOW_NAME)), region, 0.25f)
        return state.captureLayout()
    }

    /**
     * Where [name] sat before it was closed: a spots blob that puts it in [region], so a restore
     * that reads it can be told from a placement at the window's default centre spot.
     */
    private fun savedSpot(
        viewModel: GameViewModel,
        name: String,
        region: DockRegion = DockRegion.East,
    ): String {
        val spots = DockSpotMemory()
        val state = DockState(initialLayout = gameDockLayout())
        val open = openGameWindows(viewModel.mainWindowUiState.value, viewModel.windowUiStates.value)
        reconcile(state, open, register(state), spots, NoMirrorOrder)
        state.dock(DockableId(name), DockTarget.OnDockable(DockableId(MAIN_WINDOW_NAME)), region, 0.25f)
        // Closing the window records where it was; reconcile against the set without it is the
        // same pass a close goes through.
        reconcile(state, open - name, register(state), spots, NoMirrorOrder)
        return spots.encode()
    }

    private fun register(state: DockState): (String, AnchorId?) -> Unit =
        { name, anchor ->
            val id = DockableId(name)
            if (state.registry[id]?.options?.anchor != anchor || !state.registry.isRegistered(id)) {
                state.registry.register(
                    DockableSpec(
                        id = id,
                        options =
                            DockableOptions(
                                closable = dockableIsClosable(name),
                                floatable = name != MAIN_WINDOW_NAME && platformDockCapabilities.floatingWindows,
                                anchor = anchor,
                            ),
                        title = { name },
                        content = {},
                    ),
                )
            }
        }

    /** What the composition saw on its first frame, before any effect ran. */
    private class FirstFrame(
        val encodedLayout: String,
        val dockableOpen: Boolean,
        val dockableAnchor: AnchorId?,
        val reconcileCalls: Int = 0,
    )

    /**
     * Composes [rememberGameDockState] over [viewModel] and records the dock as it stands inside
     * the composition that creates it - frame 1, before `LaunchedEffect` bodies run.
     */
    private fun ComposeUiTest.composeDock(
        viewModel: GameViewModel,
        cachedLayout: PersistedApplicationLayout?,
        docked: String,
        mirrors: StateFlow<List<OpenGameWindow>> = MutableStateFlow(emptyList()),
        mirrorOrder: MirrorOrder = NoMirrorOrder,
        reconcileCalls: () -> Int = { 0 },
    ): Pair<DockState, FirstFrame> {
        var composedState: DockState? = null
        var firstFrame: FirstFrame? = null
        var firstComposition = true
        setContent {
            val state =
                rememberGameDockState(
                    viewModel = viewModel,
                    trailingActions = { _, _ -> },
                    windowContent = { _ -> },
                    mirrors = mirrors,
                    mirrorOrder = mirrorOrder,
                    cachedLayout = cachedLayout,
                )
            if (firstComposition) {
                firstComposition = false
                composedState = state
                firstFrame =
                    FirstFrame(
                        encodedLayout = DockingPersistence.encode(state.captureLayout()),
                        dockableOpen = state.isOpen(DockableId(docked)),
                        dockableAnchor =
                            state.layout.mainWindow.root
                                ?.let { currentAnchorOf(it, docked) },
                        reconcileCalls = reconcileCalls(),
                    )
            }
        }
        return composedState!! to firstFrame!!
    }

    /**
     * Composes [rememberGameDockState] over [viewModel] and keeps it mounted until [MountedDock.unmount],
     * so a test can exercise what the bridge does as its tab leaves.
     */
    private fun ComposeUiTest.composeDockUntilUnmount(
        viewModel: GameViewModel,
        cachedLayout: PersistedApplicationLayout?,
    ): MountedDock {
        val mounted = mutableStateOf(true)
        lateinit var state: DockState
        setContent {
            if (mounted.value) {
                state =
                    rememberGameDockState(
                        viewModel = viewModel,
                        trailingActions = { _, _ -> },
                        windowContent = { _ -> },
                        cachedLayout = cachedLayout,
                    )
            }
        }
        waitForIdle()
        return MountedDock(state) { mounted.value = false }
    }

    /** A mounted dock whose tab a test can leave. */
    private class MountedDock(
        val state: DockState,
        private val unmountDock: () -> Unit,
    ) {
        fun unmount() = unmountDock()
    }

    @Test
    fun `the cached arrangement is already in the state on frame 1`() =
        runComposeUiTest {
            val session = startSession()
            try {
                session.restoreRoom()
                val cached = cachedRoomArrangement(session.viewModel)
                val (state, frame) = composeDock(session.viewModel, cached, ROOM)

                assertEquals(
                    DockingPersistence.encode(cached),
                    frame.encodedLayout,
                    "the composition that creates the dock must already hold the cached arrangement",
                )
                assertTrue(frame.dockableOpen, "the cached window must be docked on frame 1")
                assertEquals(
                    WindowLocation.RIGHT.anchor,
                    frame.dockableAnchor,
                    "the cached window must be in the area the cache put it in",
                )

                waitForIdle()
                assertTrue(state.isOpen(DockableId(ROOM)), "the warm layout must survive the effect")
                assertEquals(WindowLocation.RIGHT.anchor, currentAnchorOf(state.layout.mainWindow.root!!, ROOM))
            } finally {
                session.close()
            }
        }

    @Test
    fun `without a cached layout frame 1 keeps the default and the async restore runs`() =
        runComposeUiTest {
            val session = startSession()
            try {
                session.restoreRoom()
                // A disk arrangement that differs from the window's default centre spot, so the
                // assertion below fails if the async path were bypassed and the timeout reconcile
                // simply docked the window where it opened.
                val saved = cachedRoomArrangement(session.viewModel)
                runBlocking {
                    session.viewModel.dockLayout.recordLayout { DockingPersistence.encode(saved) }
                    session.viewModel.dockLayout.flush()
                }
                var reconcileCalls = 0
                val observingOrder =
                    object : MirrorOrder by NoMirrorOrder {
                        override fun recorded(): List<String> {
                            reconcileCalls++
                            return emptyList()
                        }
                    }
                val (state, frame) =
                    composeDock(
                        viewModel = session.viewModel,
                        cachedLayout = null,
                        docked = ROOM,
                        mirrorOrder = observingOrder,
                        reconcileCalls = { reconcileCalls },
                    )

                assertFalse(
                    frame.dockableOpen,
                    "there is nothing to pre-restore without a cached layout, so frame 1 must stay empty",
                )
                assertEquals(
                    0,
                    frame.reconcileCalls,
                    "without a cached layout, frame 1 must not run synchronous reconcile",
                )

                // The ordinary path still restores the disk copy, once the effect runs.
                waitUntil(timeoutMillis = 15_000) {
                    state.isOpen(DockableId(ROOM)) &&
                        currentAnchorOf(state.layout.mainWindow.root!!, ROOM) == WindowLocation.RIGHT.anchor
                }
            } finally {
                session.close()
            }
        }

    @Test
    fun `without a connected character id frame 1 keeps the default and the async restore runs`() =
        runComposeUiTest {
            val session = startSession()
            try {
                session.restoreRoom()
                // The windows stay restored, but the connection no longer names a character: the
                // cache cannot be known to be anyone's, so the synchronous pass must stand down.
                session.client.characterId.value = null
                val cached = cachedRoomArrangement(session.viewModel)
                val (state, frame) = composeDock(session.viewModel, cached, ROOM)

                assertFalse(
                    frame.dockableOpen,
                    "an unnamed connection must not apply a cached arrangement on frame 1",
                )

                session.client.characterId.value = CHARACTER
                waitUntil(timeoutMillis = 15_000) {
                    state.isOpen(DockableId(ROOM)) &&
                        currentAnchorOf(state.layout.mainWindow.root!!, ROOM) == WindowLocation.RIGHT.anchor
                }
            } finally {
                session.close()
            }
        }

    @Test
    fun `while the window restore is pending frame 1 keeps the default and the async restore runs`() =
        runComposeUiTest {
            val mirror = mirrorOf(MIRROR, "A")
            val dao =
                GatedWindowSettingsDao(
                    WindowSettingsEntity(characterId = CHARACTER, name = ROOM, open = true),
                )
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    WindowSettingsRepository(
                        dao,
                        CharacterConfigStore(dir.resolve("gated-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                client.characterId.value = CHARACTER
                awaitWithin("the restore never asked for the character's saved windows") {
                    dao.requested.isCompleted
                }
                assertFalse(viewModel.isWindowsRestored, "the gated rows keep the restore pending")

                // A mirror is in the dock without being part of the gated window restore, so the
                // cache naming it is a difference the synchronous pass would show on frame 1.
                val cached = cachedRoomArrangement(viewModel, docked = MIRROR, mirrors = listOf(mirror))
                val (state, frame) =
                    composeDock(viewModel, cached, MIRROR, MutableStateFlow(listOf(mirror)))

                assertFalse(
                    frame.dockableOpen,
                    "a restore that has not finished must not let a cached layout paint on frame 1",
                )

                dao.release.complete(Unit)
                // The restored cache must be what placed it, not the timeout reconcile's default.
                waitUntil(timeoutMillis = 15_000) {
                    state.isOpen(DockableId(MIRROR)) &&
                        currentAnchorOf(state.layout.mainWindow.root!!, MIRROR) == WindowLocation.RIGHT.anchor
                }
            } finally {
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `a window reopened before the dock mounts keeps its saved spot`() =
        runComposeUiTest {
            val settingsDao = GatedCharacterSettingDao(gatedKey = DOCK_SPOTS_KEY)
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    container.windowSettingRepository,
                    CharacterSettingsRepository(
                        settingsDao,
                        CharacterConfigStore(dir.resolve("gated-spot-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                client.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
                awaitWithin("the restored window never reached the dock's list") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }
                // Where the window sat before it was closed: east of main, unlike the centre spot
                // its announcement defaults to.
                settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER] = savedSpot(viewModel, ROOM)

                // Closed when the cache was taken and reopened while the tab was hidden: open in the
                // view model, but with no place in the cache, so frame 1 cannot dock it.
                viewModel.closeWindow(ROOM)
                awaitWithin("the closed window never left the dock's list") {
                    viewModel.windowUiStates.value.none { it.name == ROOM }
                }
                val cached = DockState(initialLayout = gameDockLayout()).captureLayout()
                viewModel.openWindow(ROOM)
                awaitWithin("the reopened window never reached the view model") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }

                val (state, frame) = composeDock(viewModel, cached, ROOM)

                assertFalse(frame.dockableOpen, "the cached arrangement does not carry the closed window")
                awaitWithin("the background spots read never started") { settingsDao.requested.isCompleted }
                waitForIdle()
                assertFalse(
                    state.isOpen(DockableId(ROOM)),
                    "a window the cache does not carry must not be docked at its default while the spots read is pending",
                )

                settingsDao.release.complete(Unit)
                waitUntil(timeoutMillis = 15_000) {
                    state.isOpen(DockableId(ROOM)) &&
                        currentAnchorOf(state.layout.mainWindow.root!!, ROOM) == WindowLocation.RIGHT.anchor
                }
            } finally {
                settingsDao.release.complete(Unit)
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `a reopened window is redocked even when the open names match the previous pass`() =
        runComposeUiTest {
            val settingsDao = GatedCharacterSettingDao(gatedKey = DOCK_SPOTS_KEY)
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    container.windowSettingRepository,
                    CharacterSettingsRepository(
                        settingsDao,
                        CharacterConfigStore(dir.resolve("gated-chrome-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                client.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
                awaitWithin("the restored window never reached the dock's list") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }
                val cached = cachedRoomArrangement(viewModel, docked = ROOM)

                val dock = composeDockUntilUnmount(viewModel, cached)
                waitForIdle()
                assertTrue(dock.state.isOpen(DockableId(ROOM)), "the cache docks the window on frame 1")
                awaitWithin("the background spots read never started") { settingsDao.requested.isCompleted }
                waitForIdle()

                // The dock chrome takes the window out at once. The view model's close and the reopen
                // that follows land before the next composition, so the observer still sees the open
                // names it reconciled last pass - while the live dock no longer holds the window.
                dock.state.undock(DockableId(ROOM))
                viewModel.closeWindow(ROOM)
                viewModel.openWindow(ROOM)
                awaitWithin("the reopened window never reached the view model") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }
                assertFalse(dock.state.isOpen(DockableId(ROOM)), "the chrome removal left it undocked")

                waitForIdle()
                waitUntil(timeoutMillis = 15_000) { dock.state.isOpen(DockableId(ROOM)) }
            } finally {
                settingsDao.release.complete(Unit)
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `a reopened window reaches its saved spot while the merged spots write is held`() =
        runComposeUiTest {
            val settingsDao = GatedCharacterSettingDao(gatedKey = DOCK_SPOTS_KEY, gatedWriteKey = DOCK_SPOTS_KEY)
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    container.windowSettingRepository,
                    CharacterSettingsRepository(
                        settingsDao,
                        CharacterConfigStore(dir.resolve("gated-write-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                client.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
                awaitWithin("the restored window never reached the dock's list") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }
                settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER] = savedSpot(viewModel, ROOM)

                viewModel.closeWindow(ROOM)
                awaitWithin("the closed window never left the dock's list") {
                    viewModel.windowUiStates.value.none { it.name == ROOM }
                }
                val cached = DockState(initialLayout = gameDockLayout()).captureLayout()
                viewModel.openWindow(ROOM)
                awaitWithin("the reopened window never reached the view model") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }

                val dock = composeDockUntilUnmount(viewModel, cached)
                awaitWithin("the background spots read never started") { settingsDao.requested.isCompleted }
                settingsDao.release.complete(Unit)

                // Merging the stored spots makes them placeable before the merged record is written.
                awaitWithin("the merged spots were never queued for saving") { settingsDao.writeRequested.isCompleted }
                waitUntil(timeoutMillis = 15_000) {
                    dock.state.isOpen(DockableId(ROOM)) &&
                        currentAnchorOf(dock.state.layout.mainWindow.root!!, ROOM) == WindowLocation.RIGHT.anchor
                }
                assertFalse(settingsDao.writeRelease.isCompleted, "the placement must not wait for the write")
            } finally {
                settingsDao.release.complete(Unit)
                settingsDao.writeRelease.complete(Unit)
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `a close while the spots read is pending keeps the other saved spots`() =
        runComposeUiTest {
            val settingsDao = GatedCharacterSettingDao(gatedKey = DOCK_SPOTS_KEY)
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    container.windowSettingRepository,
                    CharacterSettingsRepository(
                        settingsDao,
                        CharacterConfigStore(dir.resolve("gated-merge-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                container.windowSettingRepository.openWindow(CHARACTER, THOUGHTS)
                client.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
                awaitWithin("the restored windows never reached the dock's list") {
                    viewModel.windowUiStates.value
                        .map { it.name }
                        .containsAll(listOf(ROOM, THOUGHTS))
                }
                // The stored record holds the other window's spot, saved in an earlier session.
                val saved = savedSpot(viewModel, THOUGHTS)
                settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER] = saved
                val otherSpot = DockSpotMemory().apply { restore(saved) }.peek(THOUGHTS)

                val dock = composeDockUntilUnmount(viewModel, cachedRoomArrangement(viewModel))
                awaitWithin("the background spots read never started") { settingsDao.requested.isCompleted }
                assertTrue(dock.state.isOpen(DockableId(ROOM)), "the cache carries the open window")

                // A close records ROOM's spot while the read that would bring THOUGHTS's is pending.
                viewModel.closeWindow(ROOM)
                waitUntil(timeoutMillis = 15_000) { !dock.state.isOpen(DockableId(ROOM)) }

                // The tab leaves before the read lands: the save that runs on the way out must merge
                // the spot the close recorded with the record it never read, not replace it.
                dock.unmount()
                waitForIdle()
                awaitWithin("the dock never re-read the saved spots as it left") { settingsDao.secondRead.isCompleted }
                awaitWithin("the close made while the read was pending was never saved") {
                    val written = settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER]
                    written != null &&
                        DockSpotMemory().apply { restore(written) }.let { spots ->
                            spots.peek(ROOM) != null && spots.peek(THOUGHTS) != null
                        }
                }
                assertEquals(
                    otherSpot,
                    DockSpotMemory().apply { restore(settingsDao.stored.getValue(DOCK_SPOTS_KEY to CHARACTER)) }.peek(THOUGHTS),
                    "the other window's stored spot must survive the save",
                )
            } finally {
                settingsDao.release.complete(Unit)
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `unmounting during the spots read does not dock a waiting window in the retired dock`() =
        runComposeUiTest {
            val settingsDao = GatedCharacterSettingDao(gatedKey = DOCK_SPOTS_KEY)
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    container.windowSettingRepository,
                    CharacterSettingsRepository(
                        settingsDao,
                        CharacterConfigStore(dir.resolve("gated-cancel-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                client.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
                awaitWithin("the restored window never reached the dock's list") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }
                viewModel.closeWindow(ROOM)
                awaitWithin("the closed window never left the dock's list") {
                    viewModel.windowUiStates.value.none { it.name == ROOM }
                }

                val dock = composeDockUntilUnmount(viewModel, DockState(initialLayout = gameDockLayout()).captureLayout())
                awaitWithin("the background spots read never started") { settingsDao.requested.isCompleted }
                // Reopened while the read is pending: it has no place in the cache, so it waits for
                // the read to place it - which makes it the window a stray reconcile would dock.
                viewModel.openWindow(ROOM)
                awaitWithin("the reopened window never reached the view model") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }
                waitForIdle()
                assertFalse(dock.state.isOpen(DockableId(ROOM)), "it waits for the spots read to place it")

                // The unmount cancels the read. Its cancellation must not be taken for a failed read
                // that goes on to reconcile the dock the tab just left - and a mount with no spot
                // edits of its own has nothing to preserve, so it starts no second read as it leaves.
                dock.unmount()
                waitForIdle()
                settingsDao.release.complete(Unit)
                assertFalse(
                    dock.state.isOpen(DockableId(ROOM)),
                    "a read cancelled by the unmount must not reconcile the retired dock",
                )
                // A direct read is the next call through the same DAO, so its index proves whether
                // the teardown queued a read of its own before it.
                runBlocking { settingsDao.getByKey(DOCK_SPOTS_KEY, CHARACTER) }
                assertEquals(2, settingsDao.reads.get(), "a read-only mount must not start a second read as it leaves")
            } finally {
                settingsDao.release.complete(Unit)
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `a failed spots read keeps the saved record and lets waiting windows use fallback placement`() =
        runComposeUiTest {
            val settingsDao =
                GatedCharacterSettingDao(
                    gatedKey = DOCK_SPOTS_KEY,
                    onRead = { readIndex ->
                        if (readIndex == 1) {
                            requested.complete(Unit)
                            release.await()
                        }
                        error("spots read failed")
                    },
                )
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    container.windowSettingRepository,
                    CharacterSettingsRepository(
                        settingsDao,
                        CharacterConfigStore(dir.resolve("gated-fail-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                container.windowSettingRepository.openWindow(CHARACTER, THOUGHTS)
                client.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
                awaitWithin("the restored windows never reached the dock's list") {
                    viewModel.windowUiStates.value
                        .map { it.name }
                        .containsAll(listOf(ROOM, THOUGHTS))
                }
                val saved = savedSpot(viewModel, THOUGHTS, DockRegion.East)
                settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER] = saved

                // Close THOUGHTS before caching, then reopen it so it waits for the spots read.
                viewModel.closeWindow(THOUGHTS)
                awaitWithin("THOUGHTS never left the dock's list") {
                    viewModel.windowUiStates.value.none { it.name == THOUGHTS }
                }
                val cached = cachedRoomArrangement(viewModel, docked = ROOM)
                viewModel.openWindow(THOUGHTS)
                awaitWithin("THOUGHTS never returned to the dock's list") {
                    viewModel.windowUiStates.value.any { it.name == THOUGHTS }
                }

                val dock = composeDockUntilUnmount(viewModel, cached)
                awaitWithin("the background spots read never started") { settingsDao.requested.isCompleted }
                assertFalse(dock.state.isOpen(DockableId(THOUGHTS)), "waiting window stays deferred while read is pending")

                // Close ROOM while the read is pending; its spot must not overwrite the unread saved record.
                viewModel.closeWindow(ROOM)
                waitUntil(timeoutMillis = 15_000) { !dock.state.isOpen(DockableId(ROOM)) }

                settingsDao.release.complete(Unit)
                waitUntil(timeoutMillis = 15_000) { dock.state.isOpen(DockableId(THOUGHTS)) }
                assertEquals(
                    WindowLocation.CENTER.anchor,
                    currentAnchorOf(dock.state.layout.mainWindow.root!!, THOUGHTS),
                    "after read failure, the waiting window must fall back to default placement",
                )
                assertEquals(
                    saved,
                    settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER],
                    "a failed spots read must not allow overwriting the existing stored record",
                )

                dock.unmount()
                waitForIdle()
                assertEquals(
                    saved,
                    settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER],
                    "teardown after a failed spots read must still leave the stored record intact",
                )
            } finally {
                settingsDao.release.complete(Unit)
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `a rapid remount while teardown spots read is suspended keeps the newer spot`() =
        runComposeUiTest {
            val read1Requested = CompletableDeferred<Unit>()
            val read1Hold = CompletableDeferred<Unit>()
            val read2Requested = CompletableDeferred<Unit>()
            val read2Release = CompletableDeferred<Unit>()
            val settingsDao =
                GatedCharacterSettingDao(
                    gatedKey = DOCK_SPOTS_KEY,
                    onRead = { readIndex ->
                        when (readIndex) {
                            1 -> {
                                read1Requested.complete(Unit)
                                read1Hold.await()
                            }

                            2 -> {
                                read2Requested.complete(Unit)
                                read2Release.await()
                            }
                        }
                    },
                )
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    container.windowSettingRepository,
                    CharacterSettingsRepository(
                        settingsDao,
                        CharacterConfigStore(dir.resolve("gated-remount-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                container.windowSettingRepository.openWindow(CHARACTER, THOUGHTS)
                client.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
                awaitWithin("the restored windows never reached the dock's list") {
                    viewModel.windowUiStates.value
                        .map { it.name }
                        .containsAll(listOf(ROOM, THOUGHTS))
                }
                // Old stored record has ROOM at West (and THOUGHTS at West); Dock 1 moves ROOM to East.
                val oldRoomWest = savedSpot(viewModel, ROOM, DockRegion.West)
                val otherThoughts = savedSpot(viewModel, THOUGHTS, DockRegion.West)
                settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER] =
                    DockSpotMemory()
                        .apply {
                            restore(oldRoomWest)
                            restore(otherThoughts)
                        }.encode()

                viewModel.closeWindow(THOUGHTS)
                awaitWithin("THOUGHTS never left the dock's list") {
                    viewModel.windowUiStates.value.none { it.name == THOUGHTS }
                }
                val cachedWithRoomEast = cachedRoomArrangement(viewModel, docked = ROOM, region = DockRegion.East)
                val cachedEmpty = DockState(initialLayout = gameDockLayout()).captureLayout()

                val mountId = mutableIntStateOf(1)
                var cachedForMount: PersistedApplicationLayout? = cachedWithRoomEast
                lateinit var dock1: DockState
                lateinit var dock2: DockState
                setContent {
                    when (val id = mountId.value) {
                        1, 2 -> {
                            key(id) {
                                val state =
                                    rememberGameDockState(
                                        viewModel = viewModel,
                                        trailingActions = { _, _ -> },
                                        windowContent = { _ -> },
                                        cachedLayout = cachedForMount,
                                    )
                                if (id == 1) dock1 = state else dock2 = state
                            }
                        }
                    }
                }
                waitForIdle()
                awaitWithin("Dock 1 spots read never started") { read1Requested.isCompleted }

                // Close ROOM in Dock 1 (capturing East) while read #1 is pending, then switch away.
                viewModel.closeWindow(ROOM)
                waitUntil(timeoutMillis = 15_000) { !dock1.isOpen(DockableId(ROOM)) }
                mountId.value = 0
                waitForIdle()
                awaitWithin("Dock 1 teardown read never suspended") { read2Requested.isCompleted }

                // Rapidly reopen ROOM and mount Dock 2 while Dock 1's teardown read is still suspended.
                viewModel.openWindow(ROOM)
                awaitWithin("reopened ROOM never reached viewModel") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }
                cachedForMount = cachedEmpty
                mountId.value = 2
                waitForIdle()
                waitUntil(timeoutMillis = 15_000) { dock2.isOpen(DockableId(ROOM)) }
                assertEquals(
                    WindowLocation.RIGHT.anchor,
                    currentAnchorOf(dock2.layout.mainWindow.root!!, ROOM),
                    "reopened ROOM must use the newer East spot captured by Dock 1, not the old West spot",
                )

                read2Release.complete(Unit)
                waitForIdle()
                assertEquals(
                    DockSpotMemory().apply { restore(otherThoughts) }.peek(THOUGHTS),
                    DockSpotMemory().apply { restore(settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER]) }.peek(THOUGHTS),
                    "THOUGHTS's saved spot must survive the remount",
                )
            } finally {
                read1Hold.complete(Unit)
                read2Release.complete(Unit)
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `a cached remount with a waiting window skips the duplicate initial reconcile while spots read is pending`() =
        runComposeUiTest {
            val settingsDao = GatedCharacterSettingDao(gatedKey = DOCK_SPOTS_KEY)
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    container.windowSettingRepository,
                    CharacterSettingsRepository(
                        settingsDao,
                        CharacterConfigStore(dir.resolve("gated-dedup-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                client.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
                awaitWithin("the restored window never reached the dock's list") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }
                settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER] = savedSpot(viewModel, ROOM)

                viewModel.closeWindow(ROOM)
                awaitWithin("the closed window never left the dock's list") {
                    viewModel.windowUiStates.value.none { it.name == ROOM }
                }
                val cached = DockState(initialLayout = gameDockLayout()).captureLayout()
                viewModel.openWindow(ROOM)
                awaitWithin("the reopened window never reached the view model") {
                    viewModel.windowUiStates.value.any { it.name == ROOM }
                }

                var reconcileCalls = 0
                val observingOrder =
                    object : MirrorOrder by NoMirrorOrder {
                        override fun recorded(): List<String> {
                            reconcileCalls++
                            return emptyList()
                        }
                    }
                val (state, frame) = composeDock(viewModel, cached, ROOM, mirrorOrder = observingOrder)
                assertFalse(frame.dockableOpen)
                awaitWithin("the background spots read never started") { settingsDao.requested.isCompleted }
                waitForIdle()

                assertFalse(state.isOpen(DockableId(ROOM)))
                assertEquals(
                    1,
                    reconcileCalls,
                    "Frame 1 already reconciled the cached subset; the collector must skip its duplicate pass",
                )

                settingsDao.release.complete(Unit)
                waitUntil(timeoutMillis = 15_000) { state.isOpen(DockableId(ROOM)) }
                assertTrue(reconcileCalls >= 2, "reconcile runs once the spots read completes")
            } finally {
                settingsDao.release.complete(Unit)
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `cold restore keeps a reopened window placed by an immediate spots read`() =
        runComposeUiTest {
            val settingsDao = GatedCharacterSettingDao(gatedKey = null)
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client1 = FakeWarlockClient(windowRegistry)
            val characterSettingsRepository =
                CharacterSettingsRepository(
                    settingsDao,
                    CharacterConfigStore(dir.resolve("immediate-spots-config").toString(), SystemFileSystem),
                    SettingsProblems(dir.toString()),
                )
            val viewModel1 =
                gatedViewModel(
                    container,
                    client1,
                    windowRegistry,
                    container.windowSettingRepository,
                    characterSettingsRepository,
                )
            var viewModel2: GameViewModel? = null
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                client1.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel1.isWindowsRestored }
                awaitWithin("the restored window never reached the dock's list") {
                    viewModel1.windowUiStates.value.any { it.name == ROOM }
                }
                val emptyLayout = DockState(initialLayout = gameDockLayout()).captureLayout()
                settingsDao.stored[DOCK_LAYOUT_KEY to CHARACTER] = DockingPersistence.encode(emptyLayout)
                settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER] = savedSpot(viewModel1, ROOM, DockRegion.East)

                viewModel1.closeWindow(ROOM)
                awaitWithin("the closed window never left the dock's list") {
                    viewModel1.windowUiStates.value.none { it.name == ROOM }
                }
                viewModel1.openWindow(ROOM)
                awaitWithin("the reopened window never reached the view model") {
                    viewModel1.windowUiStates.value.any { it.name == ROOM }
                }

                // Mount with an immediate spots read: the background read places ROOM before the
                // layout collector takes its first sample, so the resulting layout must still be
                // saved before the spent spot is persisted.
                val mountId = mutableIntStateOf(1)
                lateinit var dock1: DockState
                var dock2: DockState? = null
                setContent {
                    when (mountId.value) {
                        1 -> {
                            key(1) {
                                dock1 =
                                    rememberGameDockState(
                                        viewModel = viewModel1,
                                        trailingActions = { _, _ -> },
                                        windowContent = { _ -> },
                                        cachedLayout = emptyLayout,
                                    )
                            }
                        }

                        2 -> {
                            key(2) {
                                dock2 =
                                    rememberGameDockState(
                                        viewModel = viewModel2!!,
                                        trailingActions = { _, _ -> },
                                        windowContent = { _ -> },
                                        cachedLayout = null,
                                    )
                            }
                        }
                    }
                }
                waitUntil(timeoutMillis = 15_000) {
                    dock1.isOpen(DockableId(ROOM)) &&
                        currentAnchorOf(dock1.layout.mainWindow.root!!, ROOM) == WindowLocation.RIGHT.anchor
                }
                mountId.value = 0
                waitForIdle()
                runBlocking { viewModel1.close() }

                // Cold restore in a new view model over the same persisted records.
                val client2 = FakeWarlockClient(windowRegistry)
                viewModel2 =
                    gatedViewModel(
                        container,
                        client2,
                        windowRegistry,
                        container.windowSettingRepository,
                        characterSettingsRepository,
                    )
                client2.characterId.value = CHARACTER
                awaitWithin("the cold session's windows were never restored") { viewModel2.isWindowsRestored }
                awaitWithin("the cold session never got ROOM") {
                    viewModel2.windowUiStates.value.any { it.name == ROOM }
                }

                mountId.value = 2
                waitUntil(timeoutMillis = 15_000) {
                    val state = dock2 ?: return@waitUntil false
                    state.isOpen(DockableId(ROOM)) &&
                        currentAnchorOf(state.layout.mainWindow.root!!, ROOM) == WindowLocation.RIGHT.anchor
                }
            } finally {
                runBlocking {
                    viewModel1.close()
                    viewModel2?.close()
                }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `a reopened window reaches its saved spot while an earlier layout write is held`() =
        runComposeUiTest {
            val settingsDao =
                GatedCharacterSettingDao(
                    gatedKey = DOCK_SPOTS_KEY,
                    gatedWriteKey = DOCK_LAYOUT_KEY,
                    gateWrites = false,
                )
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    container.windowSettingRepository,
                    CharacterSettingsRepository(
                        settingsDao,
                        CharacterConfigStore(dir.resolve("gated-layout-write-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                container.windowSettingRepository.openWindow(CHARACTER, THOUGHTS)
                client.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
                awaitWithin("the restored windows never reached the dock's list") {
                    viewModel.windowUiStates.value
                        .map { it.name }
                        .containsAll(listOf(ROOM, THOUGHTS))
                }
                // Disk holds an older West spot; a pending spots write holds the newer East spot.
                settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER] = savedSpot(viewModel, THOUGHTS, DockRegion.West)
                val newerEastSpot = savedSpot(viewModel, THOUGHTS, DockRegion.East)
                viewModel.closeWindow(THOUGHTS)
                awaitWithin("THOUGHTS never left the dock's list") {
                    viewModel.windowUiStates.value.none { it.name == THOUGHTS }
                }
                val cachedWithRoomEast = cachedRoomArrangement(viewModel, docked = ROOM, region = DockRegion.East)

                val mountId = mutableIntStateOf(1)
                lateinit var dock1: DockState
                var dock2: DockState? = null
                setContent {
                    when (val id = mountId.value) {
                        1, 2 -> {
                            key(id) {
                                val state =
                                    rememberGameDockState(
                                        viewModel = viewModel,
                                        trailingActions = { _, _ -> },
                                        windowContent = { _ -> },
                                        cachedLayout = cachedWithRoomEast,
                                    )
                                if (id == 1) dock1 = state else dock2 = state
                            }
                        }
                    }
                }
                waitForIdle()
                awaitWithin("Dock 1 spots read never started") { settingsDao.requested.isCompleted }

                // Queue a layout write (held on unmount) and a newer spots write, then leave Dock 1
                // before its spots read completes so Dock 2 still reads spots from storage.
                settingsDao.gateWrites = true
                dock1.dock(DockableId(ROOM), DockTarget.OnDockable(DockableId(MAIN_WINDOW_NAME)), DockRegion.West, 0.25f)
                viewModel.dockLayout.recordSpots { newerEastSpot }
                mountId.value = 0
                waitForIdle()
                awaitWithin("Dock 1 layout write never started") { settingsDao.writeRequested.isCompleted }

                // Rapidly switch back while Dock 1's layout write is still held.
                settingsDao.release.complete(Unit)
                viewModel.openWindow(THOUGHTS)
                awaitWithin("THOUGHTS never returned to the dock's list") {
                    viewModel.windowUiStates.value.any { it.name == THOUGHTS }
                }
                mountId.value = 2
                waitUntil(timeoutMillis = 15_000) {
                    val state = dock2 ?: return@waitUntil false
                    state.isOpen(DockableId(THOUGHTS)) &&
                        currentAnchorOf(state.layout.mainWindow.root!!, THOUGHTS) == WindowLocation.RIGHT.anchor
                }
                assertFalse(
                    settingsDao.writeRelease.isCompleted,
                    "reopened placement must not wait on an earlier layout write",
                )
            } finally {
                settingsDao.release.complete(Unit)
                settingsDao.writeRelease.complete(Unit)
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `async fallback records the resulting layout before saving a spent spot`() =
        runComposeUiTest {
            val settingsDao = GatedCharacterSettingDao(gatedKey = null)
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client1 = FakeWarlockClient(windowRegistry)
            val characterSettingsRepository =
                CharacterSettingsRepository(
                    settingsDao,
                    CharacterConfigStore(dir.resolve("async-fallback-config").toString(), SystemFileSystem),
                    SettingsProblems(dir.toString()),
                )
            val viewModel1 =
                gatedViewModel(
                    container,
                    client1,
                    windowRegistry,
                    container.windowSettingRepository,
                    characterSettingsRepository,
                )
            var viewModel2: GameViewModel? = null
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                client1.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel1.isWindowsRestored }
                awaitWithin("the restored window never reached the dock's list") {
                    viewModel1.windowUiStates.value.any { it.name == ROOM }
                }
                val emptyLayout = DockState(initialLayout = gameDockLayout()).captureLayout()
                settingsDao.stored[DOCK_LAYOUT_KEY to CHARACTER] = DockingPersistence.encode(emptyLayout)
                settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER] = savedSpot(viewModel1, ROOM, DockRegion.East)

                // Mount 1 with cachedLayout = null: applyRestoredLayout places ROOM via its spot, then
                // unmounts without any user change so only recording the restored layout preserves it.
                val mountId = mutableIntStateOf(1)
                lateinit var dock1: DockState
                var dock2: DockState? = null
                setContent {
                    when (mountId.value) {
                        1 -> {
                            key(1) {
                                dock1 =
                                    rememberGameDockState(
                                        viewModel = viewModel1,
                                        trailingActions = { _, _ -> },
                                        windowContent = { _ -> },
                                        cachedLayout = null,
                                    )
                            }
                        }

                        2 -> {
                            key(2) {
                                dock2 =
                                    rememberGameDockState(
                                        viewModel = viewModel2!!,
                                        trailingActions = { _, _ -> },
                                        windowContent = { _ -> },
                                        cachedLayout = null,
                                    )
                            }
                        }
                    }
                }
                waitUntil(timeoutMillis = 15_000) {
                    dock1.isOpen(DockableId(ROOM)) &&
                        currentAnchorOf(dock1.layout.mainWindow.root!!, ROOM) == WindowLocation.RIGHT.anchor
                }
                mountId.value = 0
                waitForIdle()
                runBlocking { viewModel1.close() }

                // Mount 2 with cachedLayout = null over the persisted records.
                val client2 = FakeWarlockClient(windowRegistry)
                viewModel2 =
                    gatedViewModel(
                        container,
                        client2,
                        windowRegistry,
                        container.windowSettingRepository,
                        characterSettingsRepository,
                    )
                client2.characterId.value = CHARACTER
                awaitWithin("the second mount's windows were never restored") { viewModel2.isWindowsRestored }
                awaitWithin("the second mount never got ROOM") {
                    viewModel2.windowUiStates.value.any { it.name == ROOM }
                }

                mountId.value = 2
                waitUntil(timeoutMillis = 15_000) {
                    val state = dock2 ?: return@waitUntil false
                    state.isOpen(DockableId(ROOM)) &&
                        currentAnchorOf(state.layout.mainWindow.root!!, ROOM) == WindowLocation.RIGHT.anchor
                }
            } finally {
                runBlocking {
                    viewModel1.close()
                    viewModel2?.close()
                }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    @Test
    fun `a cached remount keeps the saved spot until the replacement layout write completes`() =
        runComposeUiTest {
            val l1Started = CompletableDeferred<Unit>()
            val l1Release = CompletableDeferred<Unit>()
            val l2Started = CompletableDeferred<Unit>()
            val l2Release = CompletableDeferred<Unit>()
            val settingsDao =
                GatedCharacterSettingDao(
                    gatedKey = DOCK_SPOTS_KEY,
                    gatedWriteKey = DOCK_LAYOUT_KEY,
                    gateWrites = false,
                    onWrite = { _, index ->
                        when (index) {
                            1 -> {
                                l1Started.complete(Unit)
                                l1Release.await()
                            }

                            2 -> {
                                l2Started.complete(Unit)
                                l2Release.await()
                            }
                        }
                    },
                )
            val container = testAppContainer(dir, Dispatchers.IO)
            val windowRegistry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(windowRegistry)
            val viewModel =
                gatedViewModel(
                    container,
                    client,
                    windowRegistry,
                    container.windowSettingRepository,
                    CharacterSettingsRepository(
                        settingsDao,
                        CharacterConfigStore(dir.resolve("gated-replacement-layout-config").toString(), SystemFileSystem),
                        SettingsProblems(dir.toString()),
                    ),
                )
            try {
                container.windowSettingRepository.openWindow(CHARACTER, ROOM)
                container.windowSettingRepository.openWindow(CHARACTER, THOUGHTS)
                client.characterId.value = CHARACTER
                awaitWithin("the character's windows were never restored") { viewModel.isWindowsRestored }
                awaitWithin("the restored windows never reached the dock's list") {
                    viewModel.windowUiStates.value
                        .map { it.name }
                        .containsAll(listOf(ROOM, THOUGHTS))
                }
                settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER] = savedSpot(viewModel, THOUGHTS, DockRegion.East)
                viewModel.closeWindow(THOUGHTS)
                awaitWithin("THOUGHTS never left the dock's list") {
                    viewModel.windowUiStates.value.none { it.name == THOUGHTS }
                }
                val cachedWithRoomEast = cachedRoomArrangement(viewModel, docked = ROOM, region = DockRegion.East)

                val mountId = mutableIntStateOf(1)
                lateinit var dock1: DockState
                var dock2: DockState? = null
                setContent {
                    when (val id = mountId.value) {
                        1, 2 -> {
                            key(id) {
                                val state =
                                    rememberGameDockState(
                                        viewModel = viewModel,
                                        trailingActions = { _, _ -> },
                                        windowContent = { _ -> },
                                        cachedLayout = cachedWithRoomEast,
                                    )
                                if (id == 1) dock1 = state else dock2 = state
                            }
                        }
                    }
                }
                waitForIdle()
                awaitWithin("Dock 1 spots read never started") { settingsDao.requested.isCompleted }

                // Hold Dock 1's older layout write L1 on unmount before Dock 1's spots read completes.
                settingsDao.gateWrites = true
                dock1.dock(DockableId(ROOM), DockTarget.OnDockable(DockableId(MAIN_WINDOW_NAME)), DockRegion.West, 0.25f)
                mountId.value = 0
                waitForIdle()
                awaitWithin("L1 layout write never started") { l1Started.isCompleted }

                // Reopen THOUGHTS and remount Dock 2, which places THOUGHTS and queues L2 + spot removal.
                settingsDao.release.complete(Unit)
                viewModel.openWindow(THOUGHTS)
                awaitWithin("THOUGHTS never returned to the dock's list") {
                    viewModel.windowUiStates.value.any { it.name == THOUGHTS }
                }
                mountId.value = 2
                waitUntil(timeoutMillis = 15_000) {
                    val state = dock2 ?: return@waitUntil false
                    state.isOpen(DockableId(THOUGHTS)) &&
                        currentAnchorOf(state.layout.mainWindow.root!!, THOUGHTS) == WindowLocation.RIGHT.anchor
                }

                // Finish Dock 1's older L1 while holding Dock 2's replacement L2.
                l1Release.complete(Unit)
                awaitWithin("L2 replacement layout write never started") { l2Started.isCompleted }
                // Even if a spots flush runs while L2 is held, THOUGHTS's saved spot must survive.
                assertTrue(
                    runBlocking { viewModel.dockLayout.loadSpots() }?.contains(THOUGHTS) == true,
                    "saved spot was removed before the replacement layout committed",
                )
                assertFalse(
                    settingsDao.stored[DOCK_LAYOUT_KEY to CHARACTER]?.contains(THOUGHTS) == true,
                    "replacement layout should still be held",
                )

                // Once L2 commits, the spent spot removal commits too.
                l2Release.complete(Unit)
                awaitWithin("replacement layout and spot removal never committed") {
                    settingsDao.stored[DOCK_LAYOUT_KEY to CHARACTER]?.contains(THOUGHTS) == true &&
                        settingsDao.stored[DOCK_SPOTS_KEY to CHARACTER]?.contains(THOUGHTS) == false
                }
            } finally {
                settingsDao.release.complete(Unit)
                l1Release.complete(Unit)
                l2Release.complete(Unit)
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
            }
        }

    /**
     * A [GameViewModel] over [repository], wired like [GameViewModelFactory]'s own construction, so
     * a test can withhold the window rows the restore reads.
     */
    private fun gatedViewModel(
        container: AppContainer,
        client: FakeWarlockClient,
        windowRegistry: WindowRegistry,
        repository: WindowSettingsRepository,
        characterSettingsRepository: CharacterSettingsRepository = container.characterSettingsRepository,
    ): GameViewModel =
        GameViewModel(
            windowSettingsRepository = repository,
            client = client,
            macroRepository = container.macroRepository,
            variableRepository = container.variableRepository,
            presetRepository = container.presetRepository,
            scriptManager = container.scriptManagerFactory.create(),
            characterSettingsRepository = characterSettingsRepository,
            aliasRepository = container.aliasRepository,
            actionRepository = container.actionRepository,
            windowRegistry = windowRegistry,
            progressBarSettingRepository = container.progressBarSettingRepository,
            clientSettingRepository = container.clientSettings,
            commandHistoryRepository = container.commandHistoryRepository,
            connectionRepository = container.connectionRepository,
            mudScriptStore = container.mudScriptStore,
            ioDispatcher = container.ioDispatcher,
        )

    /** Window rows whose first observation parks until [release], so a restore can be held pending. */
    private class GatedWindowSettingsDao(
        private val row: WindowSettingsEntity,
    ) : WindowSettingsDao {
        val requested = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()

        override fun observeByCharacter(characterId: String): Flow<List<WindowSettingsEntity>> =
            flow {
                requested.complete(Unit)
                release.await()
                emitAll(flowOf(listOf(row).filter { it.characterId == characterId }))
            }

        override suspend fun getByCharacter(characterId: String) = error("not used")

        override suspend fun getByName(
            characterId: String,
            name: String,
        ): WindowSettingsEntity? = error("not used")

        override suspend fun deleteByCharacter(characterId: String) = error("not used")

        override suspend fun save(windowSettings: WindowSettingsEntity) = error("not used")

        override suspend fun openWindow(
            characterId: String,
            name: String,
        ) = error("not used")

        override suspend fun closeWindow(
            characterId: String,
            name: String,
        ) = error("not used")
    }

    /**
     * Character settings in memory, with the first read of [gatedKey] held until [release]. Later
     * reads - the merge a teardown makes when the tab leaves before that first read lands - go
     * through, and complete [secondRead]. Everything else the view model reads - the script prefix,
     * fonts, phone tab order - is served from [stored] or its defaults, so only the dock's spots
     * read is withheld.
     */
    private class GatedCharacterSettingDao(
        private val gatedKey: String?,
        private val onRead: (suspend GatedCharacterSettingDao.(Int) -> Unit)? = null,
        private val gatedWriteKey: String? = null,
        @Volatile var gateWrites: Boolean = gatedWriteKey != null,
        private val onWrite: (suspend GatedCharacterSettingDao.(CharacterSettingEntity, Int) -> Unit)? = null,
    ) : CharacterSettingDao {
        val stored = ConcurrentHashMap<Pair<String, String>, String>()
        val requested = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val secondRead = CompletableDeferred<Unit>()
        val writeRequested = CompletableDeferred<Unit>()
        val writeRelease = CompletableDeferred<Unit>()
        val reads = AtomicInteger()
        val writes = AtomicInteger()

        override suspend fun getByKey(
            key: String,
            characterId: String,
        ): String? {
            if (key == gatedKey) {
                val index = reads.incrementAndGet()
                if (onRead != null) {
                    onRead.invoke(this, index)
                } else {
                    when (index) {
                        1 -> {
                            requested.complete(Unit)
                            release.await()
                        }

                        2 -> {
                            secondRead.complete(Unit)
                        }
                    }
                }
            }
            return stored[key to characterId]
        }

        override fun observeByKey(
            key: String,
            characterId: String,
        ): Flow<String?> = flowOf(stored[key to characterId])

        override suspend fun getByCharacter(characterId: String): List<CharacterSettingEntity> =
            stored.entries
                .filter { it.key.second == characterId }
                .map { (key, value) ->
                    CharacterSettingEntity(characterId = characterId, key = key.first, value = value)
                }

        override suspend fun save(characterSetting: CharacterSettingEntity) {
            if (gateWrites && characterSetting.key == gatedWriteKey) {
                val index = writes.incrementAndGet()
                if (onWrite != null) {
                    onWrite.invoke(this, characterSetting, index)
                } else {
                    writeRequested.complete(Unit)
                    writeRelease.await()
                }
            }
            stored[characterSetting.key to characterSetting.characterId] = characterSetting.value
        }

        override suspend fun insertIfAbsent(characterSetting: CharacterSettingEntity): Long =
            if (stored.putIfAbsent(characterSetting.key to characterSetting.characterId, characterSetting.value) == null) {
                1L
            } else {
                -1L
            }

        override suspend fun updateIfMatches(
            characterId: String,
            key: String,
            expected: String,
            value: String,
        ): Int {
            if (stored[key to characterId] != expected) return 0
            stored[key to characterId] = value
            return 1
        }

        override suspend fun delete(
            key: String,
            characterId: String,
        ) {
            stored.remove(key to characterId)
        }

        override suspend fun deleteByCharacter(characterId: String) {
            stored.keys.removeAll { it.second == characterId }
        }
    }

    private companion object {
        const val CHARACTER = "dr:grhim"
        const val ROOM = "room"
        const val THOUGHTS = "thoughts"
        const val MIRROR = "group-uberbar-1"
    }
}
