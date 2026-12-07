package com.ditchoom.socket.udp

/**
 * The monotonic time a loop's timers and a send's backpressure budget are measured on, in nanoseconds: the system's
 * ([SystemNanos]), or a test's that moves only when the test moves it, so what a timer or a budget does is a function
 * of the time it is given and not of how the host scheduled the thread.
 */
internal fun interface MonotonicNanos {
    fun now(): Long
}

/** `System.nanoTime()`. */
internal object SystemNanos : MonotonicNanos {
    override fun now(): Long = System.nanoTime()
}
