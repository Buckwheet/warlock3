import io.ktor.network.selector.SelectInterest
import io.ktor.network.selector.Selectable
import io.ktor.network.selector.SelectorManager
import io.ktor.network.sockets.InetSocketAddress
import io.ktor.network.sockets.Socket
import io.ktor.network.sockets.aSocket
import io.ktor.network.sockets.openWriteChannel
import io.ktor.utils.io.writeByteArray
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import warlockfe.warlock3.core.sge.SgeSettings
import warlockfe.warlock3.wrayth.network.NetworkSocket
import warlockfe.warlock3.wrayth.network.SgeClientImpl
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.nio.channels.ClosedSelectorException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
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
                    launch { replyAfterRead(sge, { server.accept() }, "hi\n".encodeToByteArray()) }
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
                    recorder.awaitParked(SelectInterest.WRITE)
                    awaitStalled(writes)
                    client.close()
                    // 1. The parked writer is no longer waiting on the peer.
                    withTimeout(timeout) { writer.join() }
                    // 2. The TCP socket really closed: draining what the kernel buffered ends at
                    // EOF, or the reset that follows surfaces as an error. A read that merely
                    // times out means the connection is still open.
                    val drain =
                        runCatching {
                            withContext(Dispatchers.IO) {
                                peerSocket.soTimeout = timeout.inWholeMilliseconds.toInt()
                                val input = peerSocket.getInputStream()
                                val buffer = ByteArray(64 * 1024)
                                while (input.read(buffer) >= 0) {
                                    // Discard until the peer sees the connection end.
                                }
                            }
                        }
                    assertTrue(
                        drain.isSuccess || drain.exceptionOrNull() !is SocketTimeoutException,
                        "peer never saw the connection end: ${drain.exceptionOrNull()}",
                    )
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

/** A real selector that reports the interests asked of it; one instance per consumer or probe. */
private class RecordingSelectorManager(
    private val delegate: SelectorManager,
) : SelectorManager by delegate {
    private val events = Channel<SelectInterest>(Channel.UNLIMITED)
    private val inFlight = ConcurrentHashMap<SelectInterest, AtomicInteger>()
    private val startedAt = ConcurrentHashMap<SelectInterest, Long>()

    suspend fun await(interest: SelectInterest) = withTimeout(timeout) { events.receiveAsFlow().first { it == interest } }

    /**
     * Waits until a single request for [interest] has been outstanding for a while, which is what
     * it means to be parked on backpressure. A selector that keeps reporting ready between two
     * writes completes each request, so the start time keeps moving and this does not return.
     */
    suspend fun awaitParked(interest: SelectInterest): Unit =
        withTimeout(timeout) {
            while (true) {
                val since = startedAt[interest] ?: 0L
                if ((inFlight[interest]?.get() ?: 0) > 0 && System.nanoTime() - since >= 200_000_000L) {
                    return@withTimeout
                }
                delay(10)
            }
        }

    override suspend fun select(
        selectable: Selectable,
        interest: SelectInterest,
    ) {
        val counter = inFlight.getOrPut(interest) { AtomicInteger() }
        counter.incrementAndGet()
        startedAt[interest] = System.nanoTime()
        events.trySend(interest)
        try {
            delegate.select(selectable, interest)
        } finally {
            counter.decrementAndGet()
        }
    }
}
