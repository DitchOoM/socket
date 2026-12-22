package com.ditchoom.file

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import kotlin.coroutines.CoroutineContext

internal actual val blockingThreads: CoroutineDispatcher get() = QueueThreads

/**
 * The system's own threads, by a dispatch queue. `Dispatchers.IO` wakes a sleeping thread for a call that finds the lane empty, which
 * costs ten times what a cached read does; a queue has its threads awake while work comes, and a coroutine on `Dispatchers.Default`, a
 * queue here too, is resumed the same way.
 */
private object QueueThreads : CoroutineDispatcher() {
    private val queue = dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)

    override fun dispatch(
        context: CoroutineContext,
        block: Runnable,
    ) = dispatch_async(queue) { block.run() }
}
