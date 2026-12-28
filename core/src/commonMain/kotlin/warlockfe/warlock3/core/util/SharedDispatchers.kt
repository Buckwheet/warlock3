package warlockfe.warlock3.core.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.IO
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.newFixedThreadPoolContext
import kotlinx.coroutines.newSingleThreadContext
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.plusAssign
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class, DelicateCoroutinesApi::class)
object SharedDispatchers {
    const val IO_PARALLELISM = 64
    const val NETWORK_PARALLELISM = 16
    const val SCRIPT_PARALLELISM = 16
    const val COMPUTE_PARALLELISM = 8
    const val FEED_PARALLELISM = 4

    /** Non-blocking network/control work (Ktor NIO, SGE login, socket loops); own threads, never behind blocking I/O. */
    val network: CoroutineDispatcher =
        InstrumentedDispatcher(newFixedThreadPoolContext(NETWORK_PARALLELISM, "warlock-network"))

    /** Blocking process/file I/O (proxy readers, file logging, config watchers); uncapped so long-lived readers don't starve each other. */
    val blockingIo: CoroutineDispatcher = InstrumentedDispatcher(Dispatchers.IO)

    val compute: CoroutineDispatcher = Dispatchers.Default.limitedParallelism(COMPUTE_PARALLELISM)
    val feed: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(FEED_PARALLELISM)

    // WSL scripts suspend between commands and have no thread affinity; Lua needs a dedicated
    // worker (below). Idle workers are reused by later scripts, each leased exclusively so one
    // script's blocking wait cannot trap another's on the same call stack.
    val scripts: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(SCRIPT_PARALLELISM)
    private val idleScriptWorkers = Channel<ExecutorCoroutineDispatcher>(Channel.UNLIMITED)
    private val createdScriptWorkers = AtomicInt(0)

    /** Optional queue-delay sampling; off by default so dispatch pays nothing unless diagnostics ask. */
    @Volatile
    var queueLatencyTracking: Boolean = false

    val networkQueueLatency: QueueLatencySnapshot
        get() = (network as InstrumentedDispatcher).latency.snapshot()

    val blockingIoQueueLatency: QueueLatencySnapshot
        get() = (blockingIo as InstrumentedDispatcher).latency.snapshot()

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

data class QueueLatencySnapshot(
    val samples: Long,
    val last: Duration,
    val max: Duration,
)

@OptIn(ExperimentalAtomicApi::class)
internal class QueueLatencyCounter {
    private val samples = AtomicLong(0L)
    private val lastNanos = AtomicLong(0L)
    private val maxNanos = AtomicLong(0L)

    fun record(delayNanos: Long) {
        samples += 1L
        lastNanos.store(delayNanos)
        var current = maxNanos.load()
        while (delayNanos > current && !maxNanos.compareAndSet(current, delayNanos)) {
            current = maxNanos.load()
        }
    }

    fun reset() {
        samples.store(0L)
        lastNanos.store(0L)
        maxNanos.store(0L)
    }

    fun snapshot() = QueueLatencySnapshot(samples.load(), lastNanos.load().nanoseconds, maxNanos.load().nanoseconds)
}

/** Measures dispatch-to-run delay when [SharedDispatchers.queueLatencyTracking] is enabled. */
internal class InstrumentedDispatcher(
    private val delegate: CoroutineDispatcher,
    private val tracking: () -> Boolean = { SharedDispatchers.queueLatencyTracking },
) : CoroutineDispatcher() {
    val latency = QueueLatencyCounter()

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        if (!tracking()) {
            delegate.dispatch(context, block)
            return
        }
        val enqueued = TimeSource.Monotonic.markNow()
        delegate.dispatch(context, TimedRunnable(enqueued, latency, block))
    }
}

private class TimedRunnable(
    private val enqueued: TimeMark,
    private val latency: QueueLatencyCounter,
    private val block: Runnable,
) : Runnable {
    override fun run() {
        latency.record(enqueued.elapsedNow().inWholeNanoseconds)
        block.run()
    }
}
