import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.wrayth.network.NetworkSocket
import warlockfe.warlock3.wrayth.network.SgeClientImpl
import java.net.ServerSocket
import java.nio.channels.ClosedSelectorException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val timeout = 5.seconds

/** Who closes a selector matters: an owned one must not leak, and a shared one must survive. */
class SelectorOwnershipTests {
    @Test
    fun ownedSelectorIsClosedByClose(): Unit =
        runBlocking {
            val client = SgeClientImpl(Dispatchers.IO)
            try {
                // Binding ignores the selector; accepting consults it.
                aSocket(client.selectorManager).tcp().bind("127.0.0.1", 0).use { server ->
                    client.close()
                    val accept = runCatching { withTimeout(timeout) { server.accept() } }
                    accept.getOrNull()?.close()
                    assertIs<ClosedSelectorException>(accept.exceptionOrNull())
                }
            } finally {
                // The regression under test is that client.close() closed this selector; close it
                // here too so a bind failure or failed assertion cannot leak the selector thread.
                client.close()
                client.selectorManager.close()
            }
        }

    @Test
    fun consumersUseSharedSelectorAndLeaveItOpen(): Unit =
        runBlocking {
            SelectorManager(Dispatchers.IO).use { shared ->
                aSocket(shared).tcp().bind("127.0.0.1", 0).use { server ->
                    val host = "127.0.0.1"
                    val port = (server.localAddress as InetSocketAddress).port
                    val sge = RecordingSelectorManager(shared)
                    val challenge = ByteArray(32) + "\n".encodeToByteArray()
                    launch { replyAfterRead(sge, { server.accept() }, challenge) }
                    SgeClientImpl(Dispatchers.IO, sge).also { client ->
                        try {
                            assertTrue(withTimeout(timeout) { client.connect(SgeSettings(host, port, ByteArray(0), secure = false)) })
                        } finally {
                            client.close()
                        }
                    }
                    probeAccept(shared, host) { aSocket(shared).tcp().connect(host, it).close() }
                    val net = RecordingSelectorManager(shared)
                    launch { replyAfterRead(net, { server.accept() }, "hi\n".encodeToByteArray()) }
                    NetworkSocket(Dispatchers.IO, net).also { client ->
                        try {
                            withTimeout(timeout) { client.connect(host, port) }
                            assertTrue(withTimeout(timeout) { client.readLine() } == "hi")
                        } finally {
                            client.close()
                        }
                    }
                    probeAccept(shared, host) { aSocket(shared).tcp().connect(host, it).close() }
                }
            }
        }

    /**
     * Ktor's close finalizer runs on the socket's own context, so it is gone if that context is
     * cancelled. When both I/O jobs have already finished, their completion callbacks have run
     * (before the close flag was set) and will not close the descriptor either. Closing then must
     * still close the transport channel.
     */
    @Test
    fun closingAfterBothIoJobsFinishedStillClosesTransport(): Unit =
        runBlocking {
            SelectorManager(Dispatchers.IO).use { shared ->
                val host = "127.0.0.1"
                aSocket(shared).tcp().bind(host, 0).use { server ->
                    val port = (server.localAddress as InetSocketAddress).port
                    val recorder = RecordingSelectorManager(shared)
                    val client = NetworkSocket(Dispatchers.IO, recorder)
                    var peer: Socket? = null
                    var transport: Selectable? = null
                    try {
                        withTimeout(timeout) { client.connect(host, port) }
                        recorder.await(SelectInterest.READ)
                        transport = recorder.parkedOn(SelectInterest.READ)
                        // Both pumps' completion callbacks are what SocketBase uses to close the
                        // channel, so signal them before triggering EOF: a late callback would
                        // otherwise be able to close the transport after close() arms the flag and
                        // let a broken finalizer pass.
                        val pumps = recorder.pumps()
                        assertEquals(2, pumps.size)
                        val pumpsFinished =
                            pumps.map { job ->
                                CompletableDeferred<Unit>().also { done -> job.invokeOnCompletion { done.complete(Unit) } }
                            }
                        peer = withTimeout(timeout) { server.accept() }
                        // The read pump finishes at EOF.
                        peer.close()
                        assertTrue(withTimeout(timeout) { client.readLine() } == null)
                        // Then the write pump finishes on the first write that fails.
                        withTimeout(timeout) {
                            while (runCatching { client.write("x") }.isSuccess) delay(10)
                        }
                        // Both completion callbacks have now run with the flag unset, and only the
                        // finalizer can still close the descriptor.
                        pumpsFinished.forEach { withTimeout(timeout) { it.await() } }
                        assertTrue(transport!!.channel.isOpen)
                        client.close()
                        withTimeout(timeout) {
                            while (transport!!.channel.isOpen) delay(10)
                        }
                    } finally {
                        client.close()
                        runCatching { transport?.channel?.close() }
                        runCatching { peer?.close() }
                    }
                }
            }
        }

    /**
     * A peer that stops reading fills the send buffer, and Ktor's writer parks on WRITE. Closing
     * the connection must release that writer and the TCP socket, and must leave the shared
     * selector able to accept another connection.
     */
    @Test
    fun closingWhileWriterIsParkedOnWriteReleasesSocketAndKeepsSharedSelector(): Unit =
        runBlocking {
            SelectorManager(Dispatchers.IO).use { shared ->
                val host = "127.0.0.1"
                // A tiny receive window makes the peer stop the connection after a few chunks, so
                // Ktor's writer is unambiguously parked on WRITE rather than merely slower than
                // the test can write.
                val server =
                    ServerSocket().apply {
                        receiveBufferSize = 4096
                        bind(java.net.InetSocketAddress(host, 0))
                    }
                val recorder = RecordingSelectorManager(shared)
                val client = NetworkSocket(Dispatchers.IO, recorder)
                val accepted = async(Dispatchers.IO) { server.accept() }
                // Independent scope: a writer the implementation fails to release must not keep
                // runBlocking (and the test) alive past its deadline.
                val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                var peer: java.net.Socket? = null
                try {
                    withTimeout(timeout) { client.connect(host, server.localPort) }
                    val peerSocket = withTimeout(timeout) { accepted.await() }
                    peer = peerSocket
                    val chunk = "x".repeat(64 * 1024)
                    val writes = AtomicLong()
                    val writer =
                        writerScope.launch {
                            try {
                                while (true) {
                                    client.write(chunk)
                                    writes.incrementAndGet()
                                }
                            } catch (_: Throwable) {
                                // Expected: teardown cancels the parked write.
                            }
                        }
                    // Let the peer's receive window close first, so the write that is outstanding
                    // is the one backpressure parked, not merely one that has not resumed yet.
                    awaitStalled(writes)
                    // The exact request teardown must interrupt: parked, and not completed yet.
                    val parkedWait = recorder.awaitParked(SelectInterest.WRITE)
                    assertTrue(!parkedWait.completion.isCompleted)
                    client.close()
                    // 1. Closing the socket itself interrupted that parked select(WRITE).
                    val waitFailure = withTimeout(timeout) { parkedWait.completion.await() }
                    assertIs<CancellationException>(waitFailure)
                    // 2. The parked application writer is no longer waiting on the peer.
                    withTimeout(timeout) { writer.join() }
                    // 3. The transport channel itself closed, asserted while the peer still is not
                    // reading: draining it would remove the backpressure a broken teardown could
                    // be waiting on, and EOF alone can come from Ktor closing only the output side.
                    withTimeout(timeout) {
                        while (parkedWait.selectable.channel.isOpen) delay(10)
                    }
                } finally {
                    client.close()
                    writerScope.cancel()
                    runCatching { peer?.close() }
                    server.close()
                }
                // 3. The shared selector still accepts.
                probeAccept(shared, host) { aSocket(shared).tcp().connect(host, it).close() }
            }
        }
}

/** Answers only once [recorder] waits for READ, so the consumer's interest reached the shared selector. */
private suspend fun replyAfterRead(
    recorder: RecordingSelectorManager,
    accept: suspend () -> Socket,
    reply: ByteArray,
) {
    accept().use {
        recorder.await(SelectInterest.READ)
        it.openWriteChannel(autoFlush = true).writeByteArray(reply)
    }
}

/** Waits until [writes] stops advancing: the peer's receive window has closed completely. */
private suspend fun awaitStalled(writes: AtomicLong) {
    withTimeout(timeout) {
        var last = writes.get()
        var quiet = 0
        while (true) {
            delay(100)
            val now = writes.get()
            if (now == last) {
                if (++quiet >= 3) return@withTimeout
            } else {
                quiet = 0
                last = now
            }
        }
    }
}

/** Connects only once a fresh accept parks on [shared], so a dead selector cannot pass unnoticed. */
private suspend fun probeAccept(
    shared: SelectorManager,
    host: String,
    connect: suspend (Int) -> Unit,
) {
    val probe = RecordingSelectorManager(shared)
    // One deadline owns the readiness wait and the accept, so a selector that stops servicing
    // readiness fails the test rather than leaving a suspended accept to hang the suite.
    withTimeout(timeout) {
        coroutineScope {
            aSocket(probe).tcp().bind(host, 0).use { server ->
                val accepted = async { server.accept() }
                probe.await(SelectInterest.ACCEPT)
                connect((server.localAddress as InetSocketAddress).port)
                accepted.await().close()
            }
        }
    }
}

/** One outstanding select request; [completion] carries what ended it, null when it reported ready. */
private class SelectWait(
    val selectable: Selectable,
    val startedAtNanos: Long = System.nanoTime(),
    val completion: CompletableDeferred<Throwable?> = CompletableDeferred(),
) {
    val parkedForNanos: Long get() = System.nanoTime() - startedAtNanos
}

/** A real selector that reports the interests asked of it; one instance per consumer or probe. */
private class RecordingSelectorManager(
    private val delegate: SelectorManager,
) : SelectorManager by delegate {
    private val events = Channel<SelectInterest>(Channel.UNLIMITED)
    private val activeWaits = ConcurrentHashMap<SelectInterest, SelectWait>()
    private val lastSelectable = ConcurrentHashMap<SelectInterest, Selectable>()
    private val socketParentJob = AtomicReference<Job?>(null)

    suspend fun await(interest: SelectInterest) = withTimeout(timeout) { events.receiveAsFlow().first { it == interest } }

    /** The selectable whose latest [interest] request went to the shared selector. */
    fun parkedOn(interest: SelectInterest): Selectable = checkNotNull(lastSelectable[interest]) { "no $interest select was made" }

    /**
     * Both I/O pump jobs of the consumer socket. Enumerated on demand: the read pump registers its
     * first READ before the write pump is attached, so a snapshot taken then can hold only one.
     */
    fun pumps(): List<Job> =
        socketParentJob
            .get()
            ?.children
            ?.toList()
            .orEmpty()

    /**
     * The request for [interest] that has been outstanding for a while and has not completed, which
     * is what it means to be parked on backpressure. A selector that keeps reporting ready between
     * two writes completes each request, so its start time keeps moving and this does not return.
     */
    suspend fun awaitParked(interest: SelectInterest): SelectWait =
        withTimeout(timeout) {
            var wait = activeWaits[interest]
            while (wait == null || wait.parkedForNanos < 200_000_000L) {
                delay(10)
                wait = activeWaits[interest]
            }
            wait
        }

    override suspend fun select(
        selectable: Selectable,
        interest: SelectInterest,
    ) {
        val wait = SelectWait(selectable)
        activeWaits[interest] = wait
        lastSelectable[interest] = selectable
        // I/O pump jobs are siblings under the socket's own context; remember that context (the
        // selecting job's parent) so pumps() can list the pumps once setup has attached them all.
        // Other interests (the connect handshake) come from a different scope.
        if (interest == SelectInterest.READ || interest == SelectInterest.WRITE) {
            currentCoroutineContext()[Job]?.parent?.let { socketParentJob.compareAndSet(null, it) }
        }
        events.trySend(interest)
        var thrown: Throwable? = null
        try {
            delegate.select(selectable, interest)
        } catch (t: Throwable) {
            thrown = t
            throw t
        } finally {
            activeWaits.remove(interest, wait)
            wait.completion.complete(thrown)
        }
    }
}
