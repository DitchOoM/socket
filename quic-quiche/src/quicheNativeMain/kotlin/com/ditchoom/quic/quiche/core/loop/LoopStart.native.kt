@file:OptIn(ObsoleteWorkersApi::class)

package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.core.observe.OpThread
import com.ditchoom.quic.quiche.core.observe.markThread
import kotlin.native.concurrent.Future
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

/** A loop's worker, and the future that completes once the worker terminated: its loop ended and nothing else was queued. */
internal class LoopWorker(
    val worker: Worker,
    val terminated: Future<Unit>,
)

/**
 * Starts the worker that runs [loop] to its end and then terminates, and returns it with the future of its termination. The loop
 * blocks only in its poller; a worker is a platform thread, so nothing else shares it. The termination is requested here, once, to
 * process the loop's job and end: the future is the worker's own word that it ended.
 */
internal fun startLoopWorker(
    loop: Loop,
    name: String,
): LoopWorker {
    // drained: each of the loop's passes is a turn (PollingDriver)
    val worker = Worker.start(name = name)
    worker.executeAfter(0L) {
        markThread(OpThread.Loop)
        loop.run()
    }
    return LoopWorker(worker, worker.requestTermination(processScheduledJobs = true))
}
