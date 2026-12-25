@file:OptIn(ObsoleteWorkersApi::class, ExperimentalForeignApi::class)

package com.ditchoom.testkit.flight

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.usleep
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.Worker
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A worker of the watch's own that checks the watch at least every [NATIVE_POLL]: a worker cannot be woken early. */
private object NativeStallTimer : StallTimer {
    override fun wake() = Unit
}

private val NATIVE_POLL: Duration = 1.seconds

internal actual fun startStallTimer(): TimerStart {
    // drained: each check is a job
    val worker = Worker.start(name = "core-flight-stall-watch")
    worker.executeAfter(0L) { checkAgainAndAgain(worker) }
    return TimerStart.Started(NativeStallTimer)
}

/** One job for each check: on Apple a worker drains its autorelease pool between jobs, and this worker never ends. */
private fun checkAgainAndAgain(worker: Worker) {
    val pause = minOf(StallWatch.check(), NATIVE_POLL)
    worker.executeAfter(pause.inWholeMicroseconds.coerceAtLeast(1L)) { checkAgainAndAgain(worker) }
}

internal actual fun pauseWatchThread(pause: Duration) {
    usleep(pause.inWholeMicroseconds.coerceIn(1L, 999_999L).toUInt())
}
