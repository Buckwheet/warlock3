package warlockfe.warlock3.app

import kotlinx.coroutines.withContext
import warlockfe.warlock3.core.client.WarlockSocket
import warlockfe.warlock3.core.util.SharedDispatchers
import java.io.InputStream

class WarlockStreamSocket(
    private val inputStream: InputStream,
) : WarlockSocket {
    private val reader = inputStream.bufferedReader()

    override var isClosed: Boolean = false

    override suspend fun connect(
        host: String,
        port: Int,
    ) {
        // No-op
    }

    override suspend fun readLine(): String? = withContext(SharedDispatchers.blockingIo) { reader.readLine() }

    override suspend fun readAvailable(min: Int): String? = withContext(SharedDispatchers.blockingIo) { reader.readLine() }

    override fun ready(): Boolean = reader.ready()

    override suspend fun write(text: String) {
        // Nothing to do here
    }

    override fun close() {
        inputStream.close()
        isClosed = true
    }
}
