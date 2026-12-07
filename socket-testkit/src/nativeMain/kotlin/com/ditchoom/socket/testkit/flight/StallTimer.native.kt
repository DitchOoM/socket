@file:OptIn(ObsoleteWorkersApi::class, ExperimentalForeignApi::class)

package com.ditchoom.socket.testkit.flight

import kotlinx.cinterop.ExperimentalForeignApi
import platform.posix.usleep
import kotlin.native.concurrent.ObsoleteWorkersApi
import kotlin.native.concurrent.TransferMode
import kotlin.native.concurrent.Worker
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A worker of the watch's own that checks the watch at least every [NATIVE_POLL]: a worker cannot be woken early. */
private object NativeStallTimer : StallTimer {
    override fun wake() = Unit
}

private val NATIVE_POLL: Duration = 1.seconds

internal actual fun startStallTimer(): TimerStart {
    Worker.start(name = "core-flight-stall-watch").execute(TransferMode.SAFE, {}) {
        while (true) pauseWatchThread(minOf(StallWatch.check(), NATIVE_POLL))
    }
    return TimerStart.Started(NativeStallTimer)
}

internal actual fun pauseWatchThread(pause: Duration) {
    usleep(pause.inWholeMicroseconds.coerceIn(1L, 999_999L).toUInt())
}
