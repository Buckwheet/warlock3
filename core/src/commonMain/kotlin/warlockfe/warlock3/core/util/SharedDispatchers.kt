package warlockfe.warlock3.core.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.newSingleThreadContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class, DelicateCoroutinesApi::class)
object SharedDispatchers {
    const val IO_PARALLELISM = 24
    const val SCRIPT_PARALLELISM = 16
    const val COMPUTE_PARALLELISM = 8
    const val FEED_PARALLELISM = 4
    val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(IO_PARALLELISM)
    val compute: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(COMPUTE_PARALLELISM)
    val feed: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(FEED_PARALLELISM)

    // WSL scripts suspend between commands and have no thread affinity; Lua needs a dedicated
    // worker (below). Idle workers are reused by later scripts, each leased exclusively so one
    // script's blocking wait cannot trap another's on the same call stack.
    val scripts: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(SCRIPT_PARALLELISM)
    private val idleScriptWorkers = Channel<ExecutorCoroutineDispatcher>(Channel.UNLIMITED)
    private val createdScriptWorkers = AtomicInt(0)

    /** Leases a dedicated worker for one Lua script; LuaState stays confined to it. */
    fun scriptThread(): ExecutorCoroutineDispatcher =
        idleScriptWorkers.tryReceive().getOrNull()
            ?: newSingleThreadContext("warlock-script-${createdScriptWorkers.fetchAndAdd(1)}")

    /** Returns a finished script's worker to the idle pool for the next script. */
    fun releaseScriptThread(worker: ExecutorCoroutineDispatcher) = idleScriptWorkers.trySend(worker)

    /** Diagnostic: Lua worker threads created so far; [scripts] never touches them. */
    val scriptSlotsIssued: Int
        get() = createdScriptWorkers.load()
}
