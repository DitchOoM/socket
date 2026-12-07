package com.ditchoom.socket.testkit.flight

import java.util.concurrent.locks.LockSupport
import kotlin.time.Duration

/** A daemon thread of the watch's own: it checks the watch, parks as long as the watch says, and [wake] unparks it. */
private class JvmStallTimer : StallTimer {
    val thread =
        Thread({
            while (true) LockSupport.parkNanos(StallWatch.check().inWholeNanoseconds.coerceAtLeast(1L))
        }, "core-flight-stall-watch").apply { isDaemon = true }

    override fun wake() = LockSupport.unpark(thread)
}

internal actual fun startStallTimer(): TimerStart = TimerStart.Started(JvmStallTimer().also { it.thread.start() })

internal actual fun pauseWatchThread(pause: Duration) = LockSupport.parkNanos(pause.inWholeNanoseconds)

/** Every live thread's name, state and stack, as `jstack` lists them. */
internal actual fun dumpThreads(): ThreadsDump {
    val text = StringBuilder()
    for ((thread, frames) in Thread.getAllStackTraces()) {
        text
            .append('"')
            .append(thread.name)
            .append("\" ")
            .append(if (thread.isDaemon) "daemon " else "")
        text
            .append("tid=")
            .append(thread.id)
            .append(' ')
            .append(thread.state)
            .append('\n')
        for (frame in frames) text.append("    at ").append(frame).append('\n')
        text.append('\n')
    }
    return ThreadsDump.Taken(text.toString())
}
