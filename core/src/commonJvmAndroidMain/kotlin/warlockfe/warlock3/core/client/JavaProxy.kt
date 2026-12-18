package warlockfe.warlock3.core.client

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.asFlow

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
    override val stdErr: Flow<String>
        get() =
            process.errorStream
                .bufferedReader()
                .lineSequence()
                .asFlow()

    override fun close() {
        process.destroy()
    }
}
