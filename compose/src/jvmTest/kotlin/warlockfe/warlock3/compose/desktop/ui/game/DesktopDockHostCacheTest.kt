package warlockfe.warlock3.compose.desktop.ui.game

import com.seanproctor.docking.persistence.captureLayout
import com.seanproctor.docking.state.DockState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import warlockfe.warlock3.compose.AppContainer
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.compose.ui.game.FakeWarlockClient
import warlockfe.warlock3.compose.ui.game.GameViewModel
import warlockfe.warlock3.compose.ui.game.gameDockLayout
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame

@OptIn(ExperimentalCoroutinesApi::class)
class DesktopDockHostCacheTest {
    private lateinit var dir: java.nio.file.Path

    @BeforeTest
    fun setUp() {
        dir = Files.createTempDirectory("desktop-dock-host-cache-test")
    }

    @AfterTest
    fun tearDown() {
        Dispatchers.resetMain()
        deleteTestDir(dir)
    }

    private suspend fun appContainer(ioDispatcher: CoroutineDispatcher): AppContainer = testAppContainer(dir, ioDispatcher)

    private fun runContainerTest(block: suspend TestScope.(AppContainer) -> Unit) =
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val app = appContainer(StandardTestDispatcher(testScheduler))
            try {
                block(app)
            } finally {
                app.externalScope.cancel()
                val job = app.externalScope.coroutineContext[Job]
                val deadline = System.nanoTime() + 5_000_000_000L
                while (job?.isCompleted == false && System.nanoTime() < deadline) {
                    advanceUntilIdle()
                    if (!job.isCompleted) Thread.sleep(5)
                }
                app.close()
                advanceUntilIdle()
            }
        }

    private suspend fun TestScope.startViewModel(container: AppContainer): GameViewModel {
        val windowRegistry = container.windowRegistryFactory.create()
        val client = FakeWarlockClient(windowRegistry)
        val gameState = GameState()
        container.gameViewModelFactory.start(
            connection = GameConnection(client, windowRegistry, key = "key", reconnect = null),
            gameState = gameState,
        )
        advanceUntilIdle()
        return assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
    }

    private fun newLayout() = DockState(initialLayout = gameDockLayout()).captureLayout()

    @Test
    fun cachedLayoutIsReturnedForTheViewModelItWasStoredFor() =
        runContainerTest { container ->
            val a = startViewModel(container)
            val host = DesktopDockHost()
            val l = newLayout()
            host.cacheLayout(a, l)
            assertSame(l, host.cachedLayoutFor(a))
            a.close()
            advanceUntilIdle()
        }

    @Test
    fun cachedLayoutIsNullBeforeAnythingIsCached() =
        runContainerTest { container ->
            val a = startViewModel(container)
            val host = DesktopDockHost()
            assertNull(host.cachedLayoutFor(a))
            a.close()
            advanceUntilIdle()
        }

    @Test
    fun aDifferentViewModelNeverReadsTheCachedLayout() =
        runContainerTest { container ->
            val a = startViewModel(container)
            val b = startViewModel(container)
            val host = DesktopDockHost()
            val l = newLayout()
            host.cacheLayout(a, l)
            assertNull(host.cachedLayoutFor(b))
            assertNull(host.cachedLayoutFor(null))
            a.close()
            b.close()
            advanceUntilIdle()
        }

    @Test
    fun cachingForANewViewModelReplacesTheOldOne() =
        runContainerTest { container ->
            val a = startViewModel(container)
            val b = startViewModel(container)
            val host = DesktopDockHost()
            val l1 = newLayout()
            val l2 = newLayout()
            host.cacheLayout(a, l1)
            host.cacheLayout(b, l2)
            assertNull(host.cachedLayoutFor(a))
            assertSame(l2, host.cachedLayoutFor(b))
            a.close()
            b.close()
            advanceUntilIdle()
        }

    @Test
    fun releaseOfTheOwnerClearsTheCache() =
        runContainerTest { container ->
            val a = startViewModel(container)
            val host = DesktopDockHost()
            host.cacheLayout(a, newLayout())
            host.release(a)
            assertNull(host.cachedLayoutFor(a))
            a.close()
            advanceUntilIdle()
        }

    @Test
    fun releaseOfAnotherViewModelKeepsTheCache() =
        runContainerTest { container ->
            val a = startViewModel(container)
            val b = startViewModel(container)
            val host = DesktopDockHost()
            val l = newLayout()
            host.cacheLayout(a, l)
            host.release(b)
            assertSame(l, host.cachedLayoutFor(a))
            a.close()
            b.close()
            advanceUntilIdle()
        }

    @Test
    fun releaseWithNoOwnerClearsTheCache() =
        runContainerTest { container ->
            val a = startViewModel(container)
            val host = DesktopDockHost()
            host.cacheLayout(a, newLayout())
            host.release()
            assertNull(host.cachedLayoutFor(a))
            a.close()
            advanceUntilIdle()
        }

    @Test
    fun releaseKeepsTheCacheAfterTheOwnerHasBeenReplacedByAnotherPublish() =
        runContainerTest { container ->
            val a = startViewModel(container)
            val b = startViewModel(container)
            val host = DesktopDockHost()
            val l = newLayout()
            host.publish(a, DockState(initialLayout = gameDockLayout()))
            host.cacheLayout(a, l)
            host.release(b)
            assertSame(l, host.cachedLayoutFor(a))
            a.close()
            b.close()
            advanceUntilIdle()
        }
}
