package warlockfe.warlock3.core.client

interface WarlockSocket {
    val isClosed: Boolean

    suspend fun connect(
        host: String,
        port: Int,
    )

    suspend fun readLine(): String?

    // Null once the peer has gone and there is nothing left to read, as with [readLine]. The end
    // of a connection is where every connection is headed, not an error, so it is a return value.
    suspend fun readAvailable(min: Int = 1): String?

    fun ready(): Boolean

    suspend fun write(text: String)

    fun close()

    /**
     * Closes the socket for an abandoned or failed session, which must not synchronize remote
     * state back to local storage. Transports that do not sync ignore this; defaults to [close].
     */
    fun closeWithoutSync() {
        close()
    }

    /**
     * Closes the socket and waits for any protocol-level close handshake to finish. Most transports
     * close synchronously, so the default only delegates to [close].
     */
    suspend fun closeAndAwait() {
        close()
    }

    /**
     * Closes without authorizing any state sync and waits for the protocol-level close handshake.
     */
    suspend fun closeWithoutSyncAndAwait() {
        closeWithoutSync()
    }
}
