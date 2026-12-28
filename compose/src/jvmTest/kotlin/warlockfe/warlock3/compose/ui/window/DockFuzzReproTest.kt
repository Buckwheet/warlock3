package warlockfe.warlock3.compose.ui.window

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.click
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.seanproctor.docking.model.WindowId
import com.seanproctor.docking.ui.DockArea
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.runBlocking
import org.jetbrains.jewel.foundation.theme.JewelTheme
import org.jetbrains.jewel.intui.standalone.theme.IntUiTheme
import org.jetbrains.jewel.intui.standalone.theme.default
import org.jetbrains.jewel.intui.standalone.theme.lightThemeDefinition
import org.jetbrains.jewel.ui.ComponentStyling
import warlockfe.warlock3.compose.GameConnection
import warlockfe.warlock3.compose.deleteTestDir
import warlockfe.warlock3.compose.desktop.ui.game.DesktopGameView
import warlockfe.warlock3.compose.model.GameScreen
import warlockfe.warlock3.compose.model.GameState
import warlockfe.warlock3.compose.testAppContainer
import warlockfe.warlock3.compose.ui.game.FakeWarlockClient
import warlockfe.warlock3.core.text.StyledString
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertIs

@OptIn(ExperimentalTestApi::class)
class DockFuzzReproTest {
    @Test
    fun fuzzDockWithStreamsAndTabs() =
        runComposeUiTest {
            val dir = Files.createTempDirectory("dock-fuzz-test")
            val container = runBlocking { testAppContainer(dir, Dispatchers.IO) }
            val registry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(registry)
            val gameState = GameState()
            runBlocking { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), gameState) }
            val viewModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
            try {
                setContent {
                    IntUiTheme(theme = JewelTheme.lightThemeDefinition(), styling = ComponentStyling.default()) {
                        DesktopGameView(
                            viewModel,
                            sideBarVisible = false,
                            Modifier.size(420.dp, 320.dp),
                        ) { state, mod -> DockArea(state, WindowId.MAIN, mod) }
                    }
                }
                waitForIdle()
                val mainStream = client.getStream("main") as ComposeTextStream
                runBlocking {
                    repeat(120) { mainStream.appendLine(StyledString("line $it")) }
                    mainStream.lines.first { it.size == 120 }
                }
                waitForIdle()
                repeat(40) { round ->
                    runBlocking {
                        repeat(3) { mainStream.appendLine(StyledString("round $round line $it")) }
                    }
                    waitForIdle()
                    if (round % 5 == 0) {
                        viewModel.openWindow("thoughts")
                        waitForIdle()
                        val thoughts = client.getStream("thoughts") as ComposeTextStream
                        runBlocking {
                            repeat(10) { thoughts.appendLine(StyledString("thought $it")) }
                            thoughts.lines.first { it.size == 10 }
                        }
                        waitForIdle()
                    }
                    if (round % 7 == 0) {
                        viewModel.selectWindow("thoughts")
                        waitForIdle()
                        viewModel.selectWindow("main")
                        waitForIdle()
                    }
                    if (round % 9 == 0) {
                        viewModel.closeWindow("thoughts")
                        waitForIdle()
                    }
                    if (round % 11 == 0) {
                        viewModel.clearStream("main")
                        waitForIdle()
                        runBlocking {
                            withTimeoutOrNull(2_000) { mainStream.lines.first { it.isEmpty() } }
                            repeat(30) { mainStream.appendLine(StyledString("fresh $it")) }
                        }
                        waitForIdle()
                    }
                }
            } finally {
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
                deleteTestDir(dir)
            }
        }

    @Test
    fun fuzzMouseOnDockedWindow() =
        runComposeUiTest {
            val dir = Files.createTempDirectory("dock-mouse-test")
            val container = runBlocking { testAppContainer(dir, Dispatchers.IO) }
            val registry = container.windowRegistryFactory.create()
            val client = FakeWarlockClient(registry)
            val gameState = GameState()
            runBlocking { container.gameViewModelFactory.start(GameConnection(client, registry, "key", null), gameState) }
            val viewModel = assertIs<GameScreen.ConnectedGameState>(gameState.screen).viewModel
            try {
                setContent {
                    IntUiTheme(theme = JewelTheme.lightThemeDefinition(), styling = ComponentStyling.default()) {
                        DesktopGameView(
                            viewModel,
                            sideBarVisible = false,
                            Modifier.size(420.dp, 320.dp),
                        ) { state, mod -> DockArea(state, WindowId.MAIN, mod) }
                    }
                }
                waitForIdle()
                val mainStream = client.getStream("main") as ComposeTextStream
                runBlocking {
                    repeat(100) { mainStream.appendLine(StyledString("line $it")) }
                    mainStream.lines.first { it.size == 100 }
                }
                waitForIdle()
                val listNode = onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.CollectionInfo))
                repeat(60) { round ->
                    runBlocking {
                        repeat(2) { n -> mainStream.appendLine(StyledString("extra $round $n")) }
                    }
                    runOnIdle { }
                    val bounds = listNode.fetchSemanticsNode().boundsInRoot
                    val x = bounds.left + bounds.width / 2f
                    val y = bounds.top + 20f + (round % 100)
                    listNode.performMouseInput {
                        moveTo(Offset(x, y))
                        press()
                        moveTo(Offset(x, y + 30f))
                        release()
                    }
                    waitForIdle()
                    listNode.performMouseInput {
                        scroll(if (round % 2 == 0) -3f else 3f)
                    }
                    waitForIdle()
                    if (round == 10 || round == 20) {
                        viewModel.selectWindow("main")
                        viewModel.closeWindow("thoughts")
                        waitForIdle()
                    }
                }
            } finally {
                runBlocking { viewModel.close() }
                container.externalScope.coroutineContext[Job]?.cancel()
                deleteTestDir(dir)
            }
        }
}
