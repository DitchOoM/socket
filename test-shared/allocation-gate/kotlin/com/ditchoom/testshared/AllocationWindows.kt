package com.ditchoom.testshared

import java.lang.management.ManagementFactory

/**
 * The one way a JVM test measures the bytes a thread allocated, so an exact-zero or exact-count gate holds the smallest of several
 * windows and not one.
 *
 * Why not one window: the thread whose code crosses a method's compile threshold asks the JIT for the compile and is charged the
 * request's constant-string resolution once (56 to 272 B in a window on CI, about one run in eight, none under `-Xbatch` or C1). A
 * real allocation per operation is in every window, so the smallest window still catches it, and a limit never has to be raised.
 *
 * `scripts/CoreDefaultsCheck.java` rule X flags a direct `getThreadAllocatedBytes` in a test outside this file.
 */
object AllocationWindows {
    /** How many windows a gate measures: one that is hit by a one-time charge leaves seven clean ones. */
    const val WINDOWS = 8

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    /** The bytes the thread [threadId] (the caller's by default) has allocated so far. */
    fun allocatedBytes(threadId: Long = Thread.currentThread().id): Long = threads.getThreadAllocatedBytes(threadId)

    /** The bytes the calling thread allocated while running [block], once. */
    inline fun bytesOf(block: () -> Unit): Long {
        val id = Thread.currentThread().id
        val before = allocatedBytes(id)
        block()
        return allocatedBytes(id) - before
    }

    /** The bytes the thread [threadId] allocated while [block] ran (which may run elsewhere, as a handed-over turn does). */
    inline fun bytesOn(
        threadId: Long,
        block: () -> Unit,
    ): Long {
        val before = allocatedBytes(threadId)
        block()
        return allocatedBytes(threadId) - before
    }

    /** The smallest of [windows] runs of [block] on the calling thread: what the code allocates every time it runs. */
    inline fun smallestOf(
        windows: Int = WINDOWS,
        block: () -> Unit,
    ): Long {
        var smallest = Long.MAX_VALUE
        repeat(windows) { smallest = minOf(smallest, bytesOf(block)) }
        return smallest
    }

    /**
     * Runs [window] up to [windows] times, each of which throws [AssertionError] if it allocated over its budget (a gate that
     * measures inside, such as the loop's callback watch). Passes when any window held, and fails with the last window's error
     * when every one did not: an allocation per call is in all of them.
     */
    inline fun holdsInSmallestOf(
        windows: Int = WINDOWS,
        window: (Int) -> Unit,
    ) {
        var last: AssertionError? = null
        for (index in 0 until windows) {
            try {
                window(index)
                return
            } catch (over: AssertionError) {
                last = over
            }
        }
        throw AssertionError("every one of $windows windows allocated: $last", last)
    }

    /** [holdsInSmallestOf] for a window that suspends. */
    suspend fun holdsInSmallestOfSuspending(
        windows: Int = WINDOWS,
        window: suspend (Int) -> Unit,
    ) {
        var last: AssertionError? = null
        for (index in 0 until windows) {
            try {
                window(index)
                return
            } catch (over: AssertionError) {
                last = over
            }
        }
        throw AssertionError("every one of $windows windows allocated: $last", last)
    }
}
