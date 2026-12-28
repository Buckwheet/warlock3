package warlockfe.warlock3.core.prefs.repositories

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import warlockfe.warlock3.core.util.FileLogger
import warlockfe.warlock3.core.util.LogType
import warlockfe.warlock3.core.util.SharedDispatchers

class LoggingRepository(
    clientSettingRepository: ClientSettingRepository,
    externalScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = SharedDispatchers.blockingIo,
    private val openLogger: (Path) -> FileLogger? = { FileLogger.getLogger(it) },
) {
    private val mutex = Mutex()

    // Read without the mutex: a monitoring estimate, and the sampler must not block on a lock.
    val openLoggerCount: Int get() = loggers.count { it.value != null }

    // Declared before [loggingSettings]: the sharing coroutine that flow starts touches this map,
    // and it runs on another thread, so anything it reads has to be assigned before it is launched.
    private val loggers = mutableMapOf<String, FileLogger?>()

    // Seeded with the settings as they stand rather than with null: the sharing coroutine is
    // dispatched, so a log line can arrive before it has collected anything, and the settings have a
    // usable value (the defaults, until client.toml is read) from the start.
    private val loggingSettings =
        clientSettingRepository
            .observeLogSettings()
            .onEach {
                withContext(ioDispatcher) {
                    mutex.withLock {
                        loggers.forEach { (_, logger) -> logger?.close() }
                        loggers.clear()
                    }
                }
            }.stateIn(externalScope, SharingStarted.Eagerly, clientSettingRepository.getLogSettings())

    suspend fun logSimple(
        name: String,
        message: () -> String,
    ) {
        log(LogType.SIMPLE, name, message)
    }

    suspend fun logComplete(
        name: String,
        message: () -> String,
    ) {
        log(LogType.COMPLETE, name, message)
    }

    private suspend fun log(
        type: LogType,
        name: String,
        message: () -> String,
    ) {
        val settings = loggingSettings.value
        if (settings.type != type) return
        withContext(ioDispatcher) {
            val logger = getLogger(settings.basePath, name)
            logger?.write(message(), settings.logTimestamps, settings.type)
        }
    }

    /** Closes and forgets the logger for [name]; the writer close finishes even if the caller is cancelled. */
    suspend fun closeLogger(name: String) {
        withContext(NonCancellable + ioDispatcher) {
            mutex.withLock {
                loggers.remove(name)?.close()
            }
        }
    }

    /** Closes every open logger, e.g. when the client shuts down. Logging can continue afterwards. */
    suspend fun close() {
        withContext(NonCancellable + ioDispatcher) {
            mutex.withLock {
                loggers.values.forEach { it?.close() }
                loggers.clear()
            }
        }
    }

    private suspend fun getLogger(
        path: String,
        name: String,
    ): FileLogger? {
        return mutex.withLock {
            loggers[name]?.let { return@withLock it }
            val directory = Path(path, name)
            val logger = openLogger(directory)
            logger.also { loggers[name] = it }
        }
    }
}
