package com.ditchoom.socket.udp

import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration

/** A [MonotonicNanos] that moves only when the test moves it. */
internal class HandMovedNanos : MonotonicNanos {
    private val nanos = AtomicLong()

    override fun now(): Long = nanos.get()

    fun advance(by: Duration) {
        nanos.addAndGet(by.inWholeNanoseconds)
    }
}
