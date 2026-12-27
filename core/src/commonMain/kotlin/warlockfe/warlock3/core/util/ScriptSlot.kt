package warlockfe.warlock3.core.util

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.CoroutineContext

/**
 * One dedicated worker thread shared by Lua scripts. A `LuaState` is confined to the thread that
 * created it, so a script keeps the slot [SharedDispatchers.scriptThread] gave it for its whole
 * life. When one script's coroutine suspends (between handler events, or while a binding waits),
 * the slot thread runs another script's queued work, which then resumes on this same thread.
 */
@OptIn(ExperimentalCoroutinesApi::class, ExperimentalAtomicApi::class, DelicateCoroutinesApi::class)
class ScriptSlot internal constructor(
    name: String,
) : CoroutineDispatcher() {
    private val worker = newSingleThreadContext(name)
    private val tasks = Channel<Runnable>(Channel.UNLIMITED)
    private val started = AtomicInt(0)

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) {
        if (started.compareAndSet(0, 1)) {
            CoroutineScope(worker).launch {
                for (task in tasks) {
                    task.run()
                }
            }
        }
        tasks.trySend(block)
    }

    /**
     * Runs [block] to completion on this slot's thread, like `runBlocking`, but while the block is
     * waiting the thread runs other work queued on this slot. Lua host functions are synchronous,
     * so a wait such as `waitForPrompt` blocks the interpreter's call; pumping the slot's queue
     * lets another script sharing the slot start or handle its events meanwhile. Must be called on
     * this slot's own thread.
     */
    fun <T> block(
        parent: Job?,
        block: suspend CoroutineScope.() -> T,
    ): T {
        var result: Result<T>? = null
        val scope = if (parent == null) CoroutineScope(this) else CoroutineScope(parent + this)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val outcome =
                try {
                    Result.success(block())
                } catch (e: Throwable) {
                    Result.failure(e)
                }
            result = outcome
        }
        while (result == null) {
            val task = tasks.tryReceive().getOrNull() ?: runBlocking { tasks.receive() }
            task.run()
        }
        return result.getOrThrow()
    }
}
