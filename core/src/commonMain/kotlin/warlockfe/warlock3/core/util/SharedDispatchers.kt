package warlockfe.warlock3.core.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.newSingleThreadContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class)
object SharedDispatchers {
    const val IO_PARALLELISM = 24
    const val SCRIPT_PARALLELISM = 16
    const val COMPUTE_PARALLELISM = 8
    const val FEED_PARALLELISM = 4
    val io: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(IO_PARALLELISM)
    val compute: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(COMPUTE_PARALLELISM)
    val feed: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(FEED_PARALLELISM)

    // Lua stays on the thread that created it; an idle script suspends, freeing its slot thread.
    private val scriptThreads by lazy { List(SCRIPT_PARALLELISM) { newSingleThreadContext("warlock-script-$it") } }
    private val nextScriptThread = AtomicInt(0)

    fun scriptThread(): CoroutineDispatcher = scriptThreads[nextScriptThread.fetchAndAdd(1).mod(SCRIPT_PARALLELISM)]

    val scripts: CoroutineDispatcher =
        object : CoroutineDispatcher() {
            override fun dispatch(
                context: CoroutineContext,
                block: Runnable,
            ) = scriptThread().dispatch(context, block)
        }
}
