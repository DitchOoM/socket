package com.ditchoom.io.loop

import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference

/**
 * A pipe a loop test seats: [source] is the end the loop watches (non-blocking), [write] puts a byte in the other end so the
 * source becomes readable. One per platform: the JDK's `Pipe`, a POSIX pipe.
 */
expect class TestPipe() {
    val source: SocketRef

    fun write()

    fun close()
}

/** Holds what a test thread waits for. The bound only turns a wait that would never end into a failed test; none depends on reaching it. */
internal class Mailbox<T> {
    private val items = AtomicReference<List<T>>(emptyList())

    fun put(item: T) {
        while (true) {
            val seen = items.load()
            if (items.compareAndSet(seen, seen + item)) return
        }
    }

    /** The next item, in the order put, or null if none came within the bound. */
    fun next(boundMillis: Long = 10_000): T? {
        val end = monotonicNanos() + boundMillis * 1_000_000L
        while (true) {
            val seen = items.load()
            if (seen.isNotEmpty() && items.compareAndSet(seen, seen.drop(1))) return seen.first()
            if (monotonicNanos() > end) return null
        }
    }

    val isEmpty: Boolean get() = items.load().isEmpty()
}

/** A one-way gate: [open] once, and [await] returns. */
internal class Gate {
    private val opened = AtomicInt(0)

    fun open() = opened.store(1)

    fun await(boundMillis: Long = 10_000): Boolean {
        val end = monotonicNanos() + boundMillis * 1_000_000L
        while (opened.load() == 0) if (monotonicNanos() > end) return false
        return true
    }
}
