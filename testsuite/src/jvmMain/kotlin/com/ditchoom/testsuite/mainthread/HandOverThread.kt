package com.ditchoom.testsuite.mainthread

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import java.util.concurrent.Executor
import java.util.concurrent.LinkedTransferQueue
import kotlin.coroutines.CoroutineContext

/**
 * One thread that runs what it is handed, in order, as a UI's main thread does. Handing it work waits for nothing, also while it ends: a
 * loop resumes its callers here, and a loop waits only in its poller. A `ThreadPoolExecutor` is not that: `execute` takes the pool's lock
 * when the pool is shut down before `execute` has returned, which the task it handed over can bring about.
 *
 * [close] lets what was handed over before it run. What comes later runs nowhere.
 */
class HandOverThread(
    thread: (Runnable) -> Thread,
) : CoroutineDispatcher(),
    Executor,
    AutoCloseable {
    private val handed = LinkedTransferQueue<Runnable>()

    init {
        thread(Runnable { runInOrder() }).apply { isDaemon = true }.start()
    }

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = execute(block)

    override fun execute(command: Runnable) = handed.offer(command).let { }

    override fun close() = execute(Last)

    private fun runInOrder() {
        while (true) {
            val next = awaitWork()
            if (next === Last) return
            next.run()
        }
    }

    /** The thread's one wait: [IDLE_WAIT] by name. */
    private fun awaitWork(): Runnable = handed.take()

    private object Last : Runnable {
        override fun run() = Unit
    }

    companion object {
        /** The method the thread waits for work in, for a tool that tells blocking calls: that wait is none. */
        const val IDLE_WAIT = "awaitWork"
    }
}
