package warlockfe.warlock3.core.client

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.flowOn
import warlockfe.warlock3.core.util.SharedDispatchers

class JavaProxy(
    argv: List<String>,
) : WarlockProxy {
    constructor(command: String) : this(splitCommand(command))

    private val process = ProcessBuilder(argv).start()

    override val isAlive: Boolean
        get() = process.isAlive
    override val stdOut: Flow<String>
        get() =
            process.inputStream
                .bufferedReader()
                .lineSequence()
                .asFlow()
                .flowOn(SharedDispatchers.blockingIo)
    override val stdErr: Flow<String>
        get() =
            process.errorStream
                .bufferedReader()
                .lineSequence()
                .asFlow()
                .flowOn(SharedDispatchers.blockingIo)

    override fun close() {
        process.destroy()
    }
}
