@file:OptIn(ObsoleteWorkersApi::class)

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.core.observe.OpThread
import com.ditchoom.quic.quiche.core.observe.markThread
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker

/** Runs [loop] on a worker of its own: see [startLoopWorker]. */
internal actual fun startLoop(
    loop: Loop,
    name: String,
): LoopStart {
    startLoopWorker(loop, name)
    return LoopStart.Started
}

/**
 * Starts the worker that runs [loop] to its end and then terminates, and returns it. The loop blocks only in its poller;
 * a worker is a platform thread, so nothing else shares it.
 */
internal fun startLoopWorker(
    loop: Loop,
    name: String,
): Worker {
    val worker = Worker.start(name = name)
    worker.executeAfter(0L) {
        markThread(OpThread.Loop)
        loop.run()
        worker.requestTermination(processScheduledJobs = false)
    }
    return worker
}
