package warlockfe.warlock3.core.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class)
object SharedDispatchers {
    const val IO_PARALLELISM = 24
    const val SCRIPT_PARALLELISM = 16
    const val COMPUTE_PARALLELISM = 8
    const val FEED_PARALLELISM = 4
    val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(IO_PARALLELISM)
    val compute: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(COMPUTE_PARALLELISM)
    val feed: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(FEED_PARALLELISM)

    // WSL scripts suspend between commands and have no thread affinity, so they run on a bounded
    // view of the shared IO pool. The dedicated slots below are reserved for Lua's thread affinity.
    val scripts: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(SCRIPT_PARALLELISM)

    private val scriptSlots: List<ScriptSlot> by lazy { List(SCRIPT_PARALLELISM) { ScriptSlot("warlock-script-$it") } }
    private val nextScriptSlot = AtomicInt(0)

    /** A dedicated slot for a Lua script; a LuaState stays on the slot thread that created it. */
    fun scriptThread(): ScriptSlot = scriptSlots[nextScriptSlot.fetchAndAdd(1).mod(SCRIPT_PARALLELISM)]

    /** Diagnostic: how many Lua slots have been handed out; [scripts] never touches them. */
    val scriptSlotsIssued: Int
        get() = nextScriptSlot.load()
}
