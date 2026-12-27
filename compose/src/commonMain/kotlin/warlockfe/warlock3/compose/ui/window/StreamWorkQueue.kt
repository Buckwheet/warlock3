package warlockfe.warlock3.compose.ui.window

import co.touchlab.kermit.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.concurrent.atomics.update
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.ExperimentalTime
import kotlin.time.TimeSource

// During a sustained burst the channel never drains, so cap how many ops run between coalesced
// flushes to bound how stale the displayed lines can get. At a few tens of microseconds per op this
// is well under one frame, while still collapsing a deep burst's hundreds of publishes into a few.
private const val MAX_OPS_BETWEEN_FLUSHES = 256

private fun Duration.toMillisDouble(): Double = inWholeMicroseconds / 1000.0

@OptIn(ExperimentalAtomicApi::class, ExperimentalTime::class)
class StreamWorkQueue(
    private val scope: CoroutineScope,
    capacity: Int = 1000,
    // Test seam: holds a producer between capturing its run and enqueueing the op.
    private val beforeSend: (() -> Unit)? = null,
) {
    private val logger = Logger.withTag("StreamWorkQueue")

    // Identifies which connection/character this queue belongs to in profiling output. Written from
    // the registry's setCharacterId on a different coroutine than the consumer that reads it, so it is
    // @Volatile for safe publication; it only labels diagnostic output.
    @Volatile
    var tag: String = "?"

    // Something with coalesced output to publish once a drain batch finishes (a ComposeTextStream).
    fun interface Flushable {
        fun flush()
    }

    // Queue entries sit in an ArrayDeque guarded by [queueLock] so tail-batch joining, capacity
    // backpressure, and shutdown rejection are atomic. [available] wakes the single consumer.
    private val queueLock = RenderLock()
    private val queue = ArrayDeque<QueueEntry>()
    private val slotWaiters = ArrayDeque<CompletableDeferred<Unit>>()
    private val maxCapacity = capacity.coerceAtLeast(1)
    private var stopped = false
    private var stopCause: Throwable? = null
    private val available = Channel<Unit>(Channel.CONFLATED)

    // Submitted-but-not-yet-started op count, maintained while profiling or backlog telemetry is enabled (it feeds the
    // queue-depth metric). It is an upper bound during backpressure: a producer increments before its
    // channel.send() may suspend, so a blocked producer is counted before its op is actually enqueued.
    private val pending = AtomicInt(0)

    // Highest pending depth since the last report, and the last peak reported for this overload.
    private val backlogPeak = AtomicInt(0)
    private var lastReportedBacklog = 0

    // Streams that produced output during the current drain batch and barriers waiting for it to be
    // published. Both are only touched from the single consumer coroutine, so need no synchronization.
    private val pendingFlushes = LinkedHashSet<Flushable>()
    private val pendingBarriers = ArrayDeque<CompletableDeferred<Unit>>()

    // Only touched by the single consumer coroutine below, so no synchronization is needed.
    private val stats = ProfileStats()
    private var sinceFlush = 0
    private var flushOverheadInOp = Duration.ZERO

    // Created on first use, so a queue that never reports allocates no channel and no coroutine.
    @Volatile private var telemetry: TelemetryHandoff? = null
    private var telemetryPublisher: Job? = null

    // Test seam: fires after each telemetry item is handled.
    @Volatile internal var afterTelemetryHandled: (() -> Unit)? = null

    // Test seam: fires when an op is accepted at the enqueue boundary, so tests can measure batching
    // where work actually enters the queue.
    @Volatile internal var onSubmit: ((label: String) -> Unit)? = null

    // Completed telemetry is published off the consumer: a blocked writer or sink cannot stall it.
    private fun enqueueTelemetry(item: StreamTelemetry) {
        val handoff =
            telemetry ?: TelemetryHandoff().also {
                telemetry = it
                if (scope.isActive) telemetryPublisher = publishTelemetry(it) else it.close()
            }
        // Each kind has its own bounded buffer, so a burst of op-wait stalls can neither crowd out a
        // flush stall nor evict the summary of the window those stalls filled. The signal only marks
        // that something is waiting, so coalescing it loses no item.
        val target =
            when {
                item.report != null -> handoff.reports
                item.flushStall -> handoff.flushStalls
                else -> handoff.opStalls
            }
        target.trySend(item)
        handoff.signal.trySend(Unit)
    }

    // Runs on a blocking-aware dispatcher, tied to the queue's scope: a parked sink must not hold a
    // worker the stream consumers need, or a few stuck sinks would stop every queue from draining.
    // Each publisher gets its own one-slot view, so parked sinks cannot occupy the shared IO workers
    // that Wrayth uses for its socket reader and peer EOF observer.
    private fun publishTelemetry(handoff: TelemetryHandoff) =
        scope.launch(Dispatchers.IO.limitedParallelism(1)) {
            for (wakeup in handoff.signal) {
                if (!isActive) break
                while (true) {
                    val item =
                        handoff.reports.tryReceive().getOrNull()
                            ?: handoff.flushStalls.tryReceive().getOrNull()
                            ?: handoff.opStalls.tryReceive().getOrNull()
                            ?: break
                    // Cancellation can arrive while a sink is parked; stop before writing anything else.
                    if (!isActive) break
                    // Recheck before the write, then again before the sink: a Stop or restart between them must suppress the callback the first check allowed.
                    val live = StreamProfiling.currentSession()
                    if (live.enabled && live.runId == item.runId) {
                        runCatching { if (item.stall != null) logger.w { item.message } else logger.i { item.message } }
                        if (isActive && StreamProfiling.currentSession() == live) {
                            runCatching {
                                item.report?.let { StreamProfiling.onReport?.invoke(it) }
                                    ?: item.stall?.let { StreamProfiling.onStall?.invoke(it) }
                            }
                        }
                    }
                    afterTelemetryHandled?.invoke()
                }
            }
        }

    init {
        val consumer =
            scope.launch(Dispatchers.Default) {
                for (signal in available) {
                    // Greedily drain whatever is queued without publishing between ops, flushing
                    // whenever the work budget is reached or the queue empties.
                    sinceFlush = 0
                    while (true) {
                        var waiterToWake: CompletableDeferred<Unit>? = null
                        val entry =
                            queueLock.withLock {
                                queue.removeFirstOrNull()?.also {
                                    if (!stopped && queue.size < maxCapacity) {
                                        waiterToWake = slotWaiters.removeFirstOrNull()
                                    }
                                }
                            } ?: break
                        waiterToWake?.complete(Unit)
                        runOp(entry.op)
                        if (entry.updates == null) stepFlushBudget()
                    }
                    if (sinceFlush > 0 || pendingFlushes.isNotEmpty() || pendingBarriers.isNotEmpty()) {
                        flushAll()
                        reportQueueBacklog()
                        completeBarriers()
                    }
                }
            }
        // If the consumer stops (its scope is cancelled) while barriers are still pending, fail their
        // awaiters instead of leaving awaitFlushed() suspended forever.
        consumer.invokeOnCompletion { cause ->
            telemetry?.close()
            val stopCause = cause ?: CancellationException("StreamWorkQueue stopped")
            val waitersToFail =
                queueLock.withLock {
                    stopped = true
                    this.stopCause = stopCause
                    queue.clear()
                    slotWaiters.toList().also { slotWaiters.clear() }
                }
            waitersToFail.forEach { it.completeExceptionally(stopCause) }
            available.close(stopCause)
            while (pendingBarriers.isNotEmpty()) {
                pendingBarriers.removeFirst().completeExceptionally(stopCause)
            }
        }
    }

    private fun stepFlushBudget() {
        if (++sinceFlush >= MAX_OPS_BETWEEN_FLUSHES) {
            flushAll()
            reportQueueBacklog()
            sinceFlush = 0
        }
    }

    private suspend fun runOp(op: suspend () -> Unit) {
        try {
            op()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            logger.e(e) { "Stream op threw" }
        }
    }

    // Request that [flushable] publish its coalesced output once the current drain batch finishes.
    // Called from within an op, i.e. on the consumer coroutine.
    fun scheduleFlush(flushable: Flushable) {
        pendingFlushes.add(flushable)
    }

    private fun flushAll() {
        if (pendingFlushes.isEmpty()) return
        val session = StreamProfiling.currentSession().takeIf { it.enabled }?.also { stats.startRunIfNeeded(it.runId) }
        val mark = if (session != null) TimeSource.Monotonic.markNow() else null
        for (flushable in pendingFlushes) {
            try {
                flushable.flush()
            } catch (e: Throwable) {
                logger.e(e) { "Stream flush threw" }
            }
        }
        val flushed = pendingFlushes.size
        pendingFlushes.clear()
        if (session == null || mark == null || StreamProfiling.currentSession() != session) return
        val flushDuration = mark.elapsedNow()
        flushOverheadInOp += flushDuration
        stats.recordFlush(flushDuration)
        if (flushDuration >= StreamProfiling.stallThreshold) {
            val endedAt = Clock.System.now()
            val stall = StreamStallEvent(tag, "flushAll", flushDuration.toMillisDouble(), flushed, endedAt.toString(), session.runId)
            val message = "[$tag] STALL: flushAll $flushDuration for $flushed streams ending $endedAt"
            enqueueTelemetry(StreamTelemetry(session.runId, message, stall, flushStall = true))
        }
        stats.maybeReport(tag, ::enqueueTelemetry)
    }

    private fun completeBarriers() {
        while (pendingBarriers.isNotEmpty()) {
            pendingBarriers.removeFirst().complete(Unit)
        }
    }

    private fun noteQueueDepth(depth: Int) {
        backlogPeak.update { maxOf(it, depth) }
    }

    // Reports each new overload peak once; reset only after the drained overload's final sample.
    private fun reportQueueBacklog() {
        val peak = backlogPeak.exchange(0)
        val active = StreamDiagnostics.enabled && StreamDiagnostics.onStreamQueueBacklog != null
        if (active && peak > StreamDiagnostics.QUEUE_BACKLOG_THRESHOLD && peak > lastReportedBacklog) {
            lastReportedBacklog = peak
            StreamDiagnostics.recordQueueBacklog(peak)
        }
        if (!active || pending.load() == 0) lastReportedBacklog = 0
    }

    suspend fun submit(
        label: String = "?",
        op: suspend () -> Unit,
    ) {
        enqueueOp(label = label, owner = null, maxBatchSize = 0, update = null, op = op)
    }

    internal suspend fun submitBatched(
        owner: Any,
        label: String = "append",
        maxBatchSize: Int,
        beforeUpdate: (() -> Unit)?,
        onUpdateError: (Throwable) -> Unit,
        update: () -> Unit,
    ) {
        val joined =
            queueLock.withLock {
                checkNotStoppedLocked()
                tryJoinTailLocked(owner, update)
            }
        if (joined) return
        val updates = ArrayDeque<() -> Unit>().apply { addLast(update) }
        enqueueOp(label = label, owner = owner, maxBatchSize = maxBatchSize, update = update, updates = updates) {
            while (updates.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val item = updates.removeFirst()
                try {
                    beforeUpdate?.invoke()
                    item()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    onUpdateError(e)
                }
                stepFlushBudget()
            }
        }
    }

    private suspend fun enqueueOp(
        label: String,
        owner: Any?,
        maxBatchSize: Int,
        update: (() -> Unit)?,
        updates: ArrayDeque<() -> Unit>? = null,
        op: suspend () -> Unit,
    ) {
        // The switch and this op's run are read together, so it cannot publish into a later run.
        val session = StreamProfiling.currentSession()
        val watchBacklog = StreamDiagnostics.enabled && StreamDiagnostics.onStreamQueueBacklog != null
        // Default path (profiling and backlog off): enqueue directly, adding no clock read, atomic, or wrapper.
        if (!session.enabled && !watchBacklog) {
            if (pushOrJoin(owner, maxBatchSize, update, updates, op)) onSubmit?.invoke(label)
            return
        }
        // Profiling enabled: wrap the op so the consumer records its queue-wait, exec time, and depth.
        val submittedAt = if (session.enabled) TimeSource.Monotonic.markNow() else null
        val queuedDepth = pending.incrementAndFetch()
        if (watchBacklog) noteQueueDepth(queuedDepth)
        // 0: counted in pending, 1: consumer decrements, 2: producer abandoned the send; exactly one wins.
        val accounting = AtomicInt(0)
        val wrapped: suspend () -> Unit = wrapped@{
            val depth = if (accounting.compareAndSet(0, 1)) pending.decrementAndFetch() else pending.load()
            if (submittedAt == null) {
                op()
                return@wrapped
            }
            val waited = submittedAt.elapsedNow()
            // A Stop or restart may land while this op waits; only the run that admitted it may
            // log or publish a stall after that.
            if (waited >= StreamProfiling.stallThreshold && StreamProfiling.currentSession() == session) {
                // The stall happened in roughly [now - waited, now]; match that window against a
                // GC/safepoint pause in the JVM log.
                val endedAt = Clock.System.now()
                val stall = StreamStallEvent(tag, label, waited.toMillisDouble(), depth, endedAt.toString(), session.runId)
                enqueueTelemetry(
                    StreamTelemetry(session.runId, "[$tag] STALL: '$label' waited $waited (queueDepth=$depth) ending $endedAt", stall),
                )
            }
            // Start the window before the op, so a first op longer than the interval still reports.
            if (StreamProfiling.currentSession() == session) stats.startRunIfNeeded(session.runId)
            flushOverheadInOp = Duration.ZERO
            val execMark = TimeSource.Monotonic.markNow()
            op()
            // The op always runs, but a run that was replaced must not reset a newer run's window.
            if (StreamProfiling.currentSession() != session) return@wrapped
            val exec = (execMark.elapsedNow() - flushOverheadInOp).coerceAtLeast(Duration.ZERO)
            stats.record(label = label, waited = waited, exec = exec, depth = depth, runId = session.runId)
            // An op that leaves output to flush must not close the window before that flush runs: the post-drain flushAll() records it then.
            if (pendingFlushes.isEmpty()) stats.maybeReport(tag, ::enqueueTelemetry)
        }
        try {
            beforeSend?.invoke()
            if (pushOrJoin(owner, maxBatchSize, update, updates, wrapped)) {
                onSubmit?.invoke(label)
            } else if (accounting.compareAndSet(0, 2)) {
                pending.decrementAndFetch()
            }
        } catch (e: Throwable) {
            if (accounting.compareAndSet(0, 2)) pending.decrementAndFetch()
            throw e
        }
    }

    private fun tryJoinTailLocked(
        owner: Any?,
        update: (() -> Unit)?,
    ): Boolean {
        val tail = if (owner != null) queue.lastOrNull() else null
        if (tail == null || tail.owner !== owner || update == null || tail.updates!!.size >= tail.maxSize) return false
        tail.updates.addLast(update)
        return true
    }

    private fun checkNotStoppedLocked() {
        if (stopped) throw stopCause ?: CancellationException("StreamWorkQueue stopped")
    }

    private suspend fun pushOrJoin(
        owner: Any?,
        maxBatchSize: Int,
        update: (() -> Unit)?,
        updates: ArrayDeque<() -> Unit>?,
        op: suspend () -> Unit,
    ): Boolean {
        while (true) {
            var waiter: CompletableDeferred<Unit>? = null
            val enqueued =
                queueLock.withLock {
                    checkNotStoppedLocked()
                    when {
                        tryJoinTailLocked(owner, update) -> {
                            false
                        }

                        queue.size < maxCapacity -> {
                            queue.addLast(QueueEntry(op, owner, maxBatchSize, updates))
                            true
                        }

                        else -> {
                            waiter = CompletableDeferred()
                            slotWaiters.addLast(waiter!!)
                            null
                        }
                    }
                }
            if (enqueued != null) {
                if (enqueued) available.trySend(Unit)
                return enqueued
            }
            val pendingWaiter = waiter!!
            try {
                pendingWaiter.await()
            } catch (e: Throwable) {
                var nextWaiter: CompletableDeferred<Unit>? = null
                queueLock.withLock {
                    if (!slotWaiters.remove(pendingWaiter) && !stopped && queue.size < maxCapacity) {
                        nextWaiter = slotWaiters.removeFirstOrNull()
                    }
                }
                nextWaiter?.complete(Unit)
                throw e
            }
        }
    }

    private class QueueEntry(
        val op: suspend () -> Unit,
        val owner: Any?,
        val maxSize: Int,
        val updates: ArrayDeque<() -> Unit>?,
    )

    // Suspend until everything submitted so far has run and its coalesced output has been published.
    // The barrier op registers a completion that the consumer fires only after the post-drain flush,
    // so on return the displayed [lines] reflect all prior submits. Intended for tests.
    suspend fun awaitFlushed() {
        val done = CompletableDeferred<Unit>()
        submit("await-flush") { pendingBarriers.add(done) }
        done.await()
    }
}

// A completed stall or report, carrying the run that produced it: the publisher revalidates the run before the write and again before the sink.
private class StreamTelemetry(
    val runId: Long,
    val message: String,
    val stall: StreamStallEvent? = null,
    val report: StreamProfileSnapshot? = null,
    val flushStall: Boolean = false,
)

// One bounded buffer per telemetry kind plus a conflated wakeup: a burst in one kind cannot evict
// another kind's item, and a coalesced signal still wakes the publisher for whatever is waiting.
private class TelemetryHandoff {
    val reports = Channel<StreamTelemetry>(4, BufferOverflow.DROP_OLDEST)
    val flushStalls = Channel<StreamTelemetry>(4, BufferOverflow.DROP_OLDEST)
    val opStalls = Channel<StreamTelemetry>(8, BufferOverflow.DROP_OLDEST)
    val signal = Channel<Unit>(Channel.CONFLATED)

    fun close() {
        signal.close()
        reports.close()
        flushStalls.close()
        opStalls.close()
    }
}

// Accumulates work-queue timings and periodically logs a summary. Single-consumer-thread only.
private class ProfileStats {
    private var windowStart = TimeSource.Monotonic.markNow()
    private var windowRunId = -1L
    private var count = 0
    private var sumWait = Duration.ZERO
    private var maxWait = Duration.ZERO
    private var sumExec = Duration.ZERO
    private var maxExec = Duration.ZERO
    private var flushCount = 0
    private var sumFlush = Duration.ZERO
    private var maxFlush = Duration.ZERO
    private var maxDepth = 0
    private val countByLabel = HashMap<String, Int>()
    private val execByLabel = HashMap<String, Duration>()

    fun startRunIfNeeded(runId: Long) = if (runId != windowRunId) reset(runId) else Unit

    fun record(
        label: String,
        waited: Duration,
        exec: Duration,
        depth: Int,
        runId: Long,
    ) {
        // Never mix ops from different profiling runs in one window.
        if (runId != windowRunId) reset(runId)
        count++
        sumWait += waited
        if (waited > maxWait) maxWait = waited
        sumExec += exec
        if (exec > maxExec) maxExec = exec
        if (depth > maxDepth) maxDepth = depth
        countByLabel[label] = (countByLabel[label] ?: 0) + 1
        execByLabel[label] = (execByLabel[label] ?: Duration.ZERO) + exec
    }

    fun recordFlush(flush: Duration) {
        flushCount++
        sumFlush += flush
        if (flush > maxFlush) maxFlush = flush
    }

    fun maybeReport(
        tag: String,
        emit: (StreamTelemetry) -> Unit,
    ) {
        val elapsed = windowStart.elapsedNow()
        if (elapsed < StreamProfiling.reportInterval) return
        val runId = windowRunId
        val current = StreamProfiling.currentSession()
        if ((count > 0 || flushCount > 0) && current.enabled && current.runId == runId) {
            val breakdown =
                execByLabel.entries
                    .sortedByDescending { it.value }
                    .joinToString(", ") { (label, total) -> "$label x${countByLabel[label]}=$total" }
            emit(
                StreamTelemetry(
                    runId,
                    "[$tag] $count ops in $elapsed | queue-wait avg=${sumWait / count.coerceAtLeast(1)} max=$maxWait" +
                        " | exec avg=${sumExec / count.coerceAtLeast(1)} max=$maxExec | peakDepth=$maxDepth" +
                        " | flush $flushCount avg=${sumFlush / flushCount.coerceAtLeast(1)} max=$maxFlush | $breakdown",
                    report =
                        StreamProfileSnapshot(
                            tag = tag,
                            ops = count,
                            windowMs = elapsed.inWholeMilliseconds,
                            avgWaitMs = (sumWait / count.coerceAtLeast(1)).toMillisDouble(),
                            maxWaitMs = maxWait.toMillisDouble(),
                            avgExecMs = (sumExec / count.coerceAtLeast(1)).toMillisDouble(),
                            maxExecMs = maxExec.toMillisDouble(),
                            peakDepth = maxDepth,
                            topOps = breakdown,
                            runId = runId,
                            flushCount = flushCount,
                            avgFlushMs = (sumFlush / flushCount.coerceAtLeast(1)).toMillisDouble(),
                            maxFlushMs = maxFlush.toMillisDouble(),
                        ),
                ),
            )
        }
        // Re-baseline to the run whose window just closed, not whatever run is current now. Resetting
        // to a newer run here would open its window early, folding an idle gap into its first report.
        reset(runId)
    }

    private fun reset(runId: Long) {
        windowRunId = runId
        windowStart = TimeSource.Monotonic.markNow()
        count = 0
        sumWait = Duration.ZERO
        maxWait = Duration.ZERO
        sumExec = Duration.ZERO
        maxExec = Duration.ZERO
        flushCount = 0
        sumFlush = Duration.ZERO
        maxFlush = Duration.ZERO
        maxDepth = 0
        countByLabel.clear()
        execByLabel.clear()
    }
}
