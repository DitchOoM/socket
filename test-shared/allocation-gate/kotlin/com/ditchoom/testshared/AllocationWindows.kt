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

    /** The bytes each of the threads [threadIds] has allocated so far (a negative entry: that thread is gone). */
    fun allocatedBytes(threadIds: LongArray): LongArray = threads.getThreadAllocatedBytes(threadIds)

    /** The bytes the calling thread allocated while running [block], once. */
    inline fun bytesOf(block: () -> Unit): Long {
        val id = Thread.currentThread().id
        // A failed gate's explanation repeats the test under an allocation recording and keeps only what happened inside these windows
        // (AllocationRecorder). Outside that repeat the flag is false: one static read, no allocation, nothing inside the measured span.
        val recording = AllocationRecorder.recording
        val before = allocatedBytes(id)
        if (recording) AllocationRecorder.windowOpens(id)
        block()
        val after = allocatedBytes(id)
        if (recording) AllocationRecorder.windowCloses(id, after - before)
        return after - before
    }

    /** The bytes the thread [threadId] allocated while [block] ran (which may run elsewhere, as a handed-over turn does). */
    inline fun bytesOn(
        threadId: Long,
        block: () -> Unit,
    ): Long {
        val recording = AllocationRecorder.recording
        val before = allocatedBytes(threadId)
        if (recording) AllocationRecorder.windowOpens(threadId)
        block()
        val after = allocatedBytes(threadId)
        if (recording) AllocationRecorder.windowCloses(threadId, after - before)
        return after - before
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

    /**
     * What the JDK's own selector allocates on a loop thread for each ready event, which no code of ours can remove: every JDK
     * selector (epoll, kqueue, wepoll; JDK 25) keys its channels by a `Map<Integer, SelectionKeyImpl>` and boxes the descriptor to
     * look one up, 16 B an `Integer` once the descriptor is past the cache (above 127, as every Windows socket handle is).
     */
    sealed interface SelectorBoxing {
        /** A descriptor inside Integer's cache: the selector allocates nothing, and the gate's own expectation is exact. */
        data object Never : SelectorBoxing

        /** A handle past the cache, on every ready event: the bytes over the gate's expectation are whole boxes, at most one per operation. */
        data object OnEveryReady : SelectorBoxing
    }

    /** The selector of this host: Windows' handles are always past the cache. */
    val selectorBoxing: SelectorBoxing =
        if (System.getProperty("os.name").lowercase().contains("windows")) SelectorBoxing.OnEveryReady else SelectorBoxing.Never

    private const val BOX_BYTES = 16L

    /**
     * Asserts the bytes a loop thread allocated over [operations] ([measured], the smallest window): [expected] where the host's
     * selector boxes nothing; where it boxes, [expected] and whole boxes, no more than one for each operation. A byte that is
     * not a box is the code's own and fails on every host.
     */
    fun assertLoopBytes(
        expected: Long,
        measured: Long,
        operations: Int,
        what: String,
    ) {
        when (selectorBoxing) {
            SelectorBoxing.Never -> if (measured != expected) throw AssertionError("$what: expected <$expected> but was <$measured>")
            SelectorBoxing.OnEveryReady -> {
                val over = measured - expected
                if (over < 0 || over % BOX_BYTES != 0L || over > operations * BOX_BYTES) {
                    throw AssertionError(
                        "$what: expected <$expected> plus whole selector boxes (16 B each, at most $operations) but was <$measured>",
                    )
                }
            }
        }
    }
}
