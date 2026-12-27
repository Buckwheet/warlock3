package warlockfe.warlock3.scripting

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.io.files.SystemFileSystem
import warlockfe.warlock3.core.prefs.repositories.VariableRepository
import warlockfe.warlock3.core.util.SharedDispatchers
import warlockfe.warlock3.scripting.lua.LuaEngine
import warlockfe.warlock3.scripting.lua.LuaScriptInstance
import warlockfe.warlock3.scripting.wsl.FakeHighlightRepository
import warlockfe.warlock3.scripting.wsl.FakeNameRepository
import warlockfe.warlock3.scripting.wsl.FakeScriptManager
import warlockfe.warlock3.scripting.wsl.FakeSoundPlayer
import warlockfe.warlock3.scripting.wsl.WslEngine
import warlockfe.warlock3.scripting.wsl.WslScriptInstance
import warlockfe.warlock3.scripting.wsl.newTestConfigStore
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertSame

/**
 * Script instances used to take their own `Dispatchers.IO` scope per script, so blocking scripts
 * pinned arbitrary workers of the shared pool. Every instance, across tabs and both engines, must
 * reuse the one bounded script dispatcher.
 */
class ScriptDispatcherReuseTest {
    @AfterTest
    fun deleteTempFiles() = deleteTestTempPaths()

    @Test
    fun `script instances from multiple sessions share the bounded script dispatcher`() {
        val wslEngine =
            WslEngine(
                FakeHighlightRepository(),
                FakeNameRepository(),
                VariableRepository(newTestConfigStore()),
                FakeSoundPlayer(),
                SystemFileSystem,
            )
        val luaEngine = LuaEngine(VariableRepository(newTestConfigStore()), FakeSoundPlayer(), SystemFileSystem)
        val scriptManager = FakeScriptManager()
        repeat(3) { index ->
            val wsl = wslEngine.createStringInstance(index.toLong(), "wsl-$index", "", scriptManager) as WslScriptInstance
            val lua = luaEngine.createStringInstance(index.toLong(), "lua-$index", "", scriptManager) as LuaScriptInstance
            assertSame(SharedDispatchers.scripts, wsl.scope.dispatcher(), "wsl instance $index has its own dispatcher")
            assertSame(SharedDispatchers.scripts, lua.scope.dispatcher(), "lua instance $index has its own dispatcher")
        }
    }

    private fun CoroutineScope.dispatcher(): CoroutineDispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
}
