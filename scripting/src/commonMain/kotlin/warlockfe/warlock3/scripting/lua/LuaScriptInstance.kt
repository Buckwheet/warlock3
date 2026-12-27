package warlockfe.warlock3.scripting.lua

import com.seanproctor.lua.LuaConfig
import com.seanproctor.lua.LuaState
import com.seanproctor.lua.LuaSyntaxError
import com.seanproctor.lua.LuaValue
import com.seanproctor.lua.StdLib
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.io.buffered
import kotlinx.io.files.FileSystem
import kotlinx.io.files.Path
import kotlinx.io.readString
import warlockfe.warlock3.core.client.SendCommandType
import warlockfe.warlock3.core.client.WarlockClient
import warlockfe.warlock3.core.prefs.repositories.VariableRepository
import warlockfe.warlock3.core.script.ScriptInstance
import warlockfe.warlock3.core.script.ScriptManager
import warlockfe.warlock3.core.script.ScriptStatus
import warlockfe.warlock3.core.text.StyledString
import warlockfe.warlock3.core.text.WarlockStyle
import warlockfe.warlock3.core.util.SharedDispatchers
import warlockfe.warlock3.core.util.SoundPlayer
import warlockfe.warlock3.core.util.parseArguments

/** Thrown by the script bindings to unwind a script that has been stopped. */
class StopException : Exception("Script stopped")

/**
 * A Lua script: read from [file], or given as [content] (an action button's script, or the one
 * the MUD sent). It runs top to bottom, and then, if it registered handlers with `onGmcp`,
 * `onLine` or `onStreamLine`, keeps running to serve them until it is stopped or the connection closes.
 */
class LuaScriptInstance(
    override val id: Long,
    override val name: String,
    private val file: Path?,
    private val content: String?,
    private val variableRepository: VariableRepository,
    private val soundPlayer: SoundPlayer,
    private val scriptManager: ScriptManager,
    private val fileSystem: FileSystem,
    // Where the script runs and waits; null leases a dedicated worker thread, returned when the
    // script ends. Only a test has reason to pass another.
    dispatcher: CoroutineDispatcher? = null,
    auxDispatcher: CoroutineDispatcher = SharedDispatchers.compute,
) : ScriptInstance {
    internal val statusFlow = MutableStateFlow(ScriptStatus.NotStarted)

    override val status: ScriptStatus
        get() = statusFlow.value

    internal val job = Job()
    private val ownedWorker: ExecutorCoroutineDispatcher? =
        if (dispatcher == null) SharedDispatchers.scriptThread() else null
    internal val scope = CoroutineScope(job + (dispatcher ?: ownedWorker!!))
    internal val auxScope = CoroutineScope(job + auxDispatcher)

    override fun start(
        client: WarlockClient,
        argumentString: String,
        onStop: () -> Unit,
        commandHandler: suspend (String) -> SendCommandType,
    ) {
        setStatus(ScriptStatus.Running)
        val arguments = parseArguments(argumentString)
        scope.launch {
            try {
                val code = content ?: fileSystem.source(checkNotNull(file)).buffered().use { it.readString() }
                // The whole interpreter lifetime stays inside this one blocking block, so the
                // state never leaves the thread it was created on (LuaState is thread-confined).
                // DEBUG is opened only so the bindings can install their watchdog hook; the
                // bootstrap removes the debug table before the script runs.
                LuaState(LuaConfig(stdlibs = StdLib.SAFE_DEFAULT + StdLib.DEBUG)).use { lua ->
                    val bindings =
                        LuaBindings(
                            lua = lua,
                            client = client,
                            instance = this@LuaScriptInstance,
                            variableRepository = variableRepository,
                            soundPlayer = soundPlayer,
                            fileSystem = fileSystem,
                            scriptDir = file?.parent,
                        )
                    bindings.install()
                    val chunk = lua.load(code, "@$name")
                    lua.call(chunk, arguments.map { LuaValue.Str(it) })
                    // Returns at once unless the script registered handlers.
                    bindings.serveHandlers()
                }
            } catch (e: LuaSyntaxError) {
                client.print(StyledString("Script error: ${e.message}", style = WarlockStyle.Error))
            } catch (e: Exception) {
                // A stop() or exit() unwinds the script with a Lua error whose original exception
                // is lost at the interpreter boundary, so a stopped status means a clean shutdown.
                if (statusFlow.value != ScriptStatus.Stopped) {
                    client.print(StyledString("Script error: ${e.message}", style = WarlockStyle.Error))
                }
            } finally {
                scope.cancel()
                // Give the worker to the next script before reporting Stopped, so a replacement
                // can reuse it as soon as observers see this one finished.
                ownedWorker?.let { SharedDispatchers.releaseScriptThread(it) }
                setStatus(ScriptStatus.Stopped)
                onStop()
            }
        }
    }

    override fun stop() {
        setStatus(ScriptStatus.Stopped)
        // Aborts any wait the script is blocked in; the script thread then unwinds on its own.
        scope.cancel()
    }

    override fun suspend() {
        setStatus(ScriptStatus.Suspended)
    }

    override fun resume() {
        setStatus(ScriptStatus.Running)
    }

    internal fun setStatus(newStatus: ScriptStatus) {
        statusFlow.value = newStatus
        scriptManager.scriptStateChanged(this)
    }

    /**
     * Runs a binding's suspend block to completion on the script's own thread. Stopping the script
     * cancels [job], which aborts the block and unwinds the script as a Lua error.
     */
    internal fun <T> blocking(block: suspend CoroutineScope.() -> T): T = runBlocking(job) { block() }

    /**
     * Called from the bindings on the script's thread: blocks while the script is suspended and
     * throws [StopException] once it has been stopped.
     */
    internal fun checkStatus() {
        if (statusFlow.value == ScriptStatus.Suspended) {
            blocking { statusFlow.first { it != ScriptStatus.Suspended } }
        }
        if (statusFlow.value == ScriptStatus.Stopped) {
            throw StopException()
        }
    }

    /** Suspending equivalent of [checkStatus] for use inside the bindings' wait loops. */
    internal suspend fun awaitRunning() {
        statusFlow.first { it != ScriptStatus.Suspended }
        if (statusFlow.value == ScriptStatus.Stopped) {
            throw StopException()
        }
    }
}
