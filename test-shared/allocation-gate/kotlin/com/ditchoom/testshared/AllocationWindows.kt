package com.ditchoom.testshared

import java.lang.management.ManagementFactory

/**
 * The one way a JVM test measures the bytes a thread allocated. The raw counter is not reachable from a test: a gate gets its number
 * from a function that measures several rounds and keeps each thread's smallest ([smallestOf], [smallestOn], [roundsOn], [phasesOn],
 * [roundOn] with [smallest], [Tally]), so one window does not compile as a gate.
 *
 * Why the smallest of several: the thread whose code crosses a method's compile threshold asks the JIT for the compile and is charged
 * the request's constant-string resolution once (56 to 272 B in a window on CI, about one run in eight, none under `-Xbatch` or C1);
 * the first stall report of a process loads its classes on the lane that held the step (45 KB). A real allocation per operation is in
 * every round, so the smallest round still catches it, and a limit never has to be raised.
 *
 * A test that asserts a TOTAL (a first-use cost, bytes a thing keeps) says so by calling [totalOfOneRun] / [totalMarkOn]; the files
 * that may are listed, with why, in `scripts/CoreDefaultsCheck.java` rule X, which also flags a direct `getThreadAllocatedBytes` /
 * `currentThreadAllocatedBytes` in a test outside this file.
 */
object AllocationWindows {
    /** How many windows a gate measures: one that is hit by a one-time charge leaves seven clean ones. */
    const val WINDOWS = 8

    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    // The raw counter is not reachable from a test: a gate gets its number from a function below that measures several rounds and
    // keeps each thread's smallest. A single window therefore does not compile (a one-time charge, such as the class loading of the
    // process's first stall report, 45 KB, lands in one round and is a cost per operation in none).
    @PublishedApi
    internal fun allocatedBytes(threadId: Long): Long =
        if (threadId == ALL_THREADS) {
            threads.getThreadAllocatedBytes(threads.allThreadIds).sumOf { maxOf(it, 0L) }
        } else {
            threads.getThreadAllocatedBytes(threadId)
        }

    /** As a thread id: every thread of the process, summed (a threads gone count nothing). For a gate that holds a whole process's cost. */
    const val ALL_THREADS = -1L

    /** One window: the bytes [threadId] allocated while [block] ran. Only the measuring functions of this object call it. */
    @PublishedApi
    internal inline fun window(
        threadId: Long,
        block: () -> Unit,
    ): Long {
        // A failed gate's explanation repeats the test under an allocation recording and keeps only what happened inside these windows
        // (AllocationRecorder). Outside that repeat the flag is false: one static read, no allocation, nothing inside the measured span.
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
    ): Long = smallestOn(Thread.currentThread().id, windows, block)

    /** The smallest of [windows] runs of [block] as the thread [threadId] saw them (which may run elsewhere, as a handed-over turn does). */
    inline fun smallestOn(
        threadId: Long,
        windows: Int = WINDOWS,
        block: () -> Unit,
    ): Long {
        require(windows >= 2) { "a gate holds the smallest of several windows, not one: $windows" }
        var smallest = Long.MAX_VALUE
        repeat(windows) { smallest = minOf(smallest, window(threadId, block)) }
        return smallest
    }

    /**
     * Every round's bytes of each thread in [threadIds], from [windows] runs of [block]. [smallest] is the gate's number; [all] is for
     * the evidence a gate prints.
     */
    class Rounds(
        private val perRound: Array<LongArray>,
    ) {
        /** The smallest bytes thread number [thread] (its index in the ids measured) allocated in any round. */
        fun smallest(thread: Int): Long = perRound.minOf { it[thread] }

        /**
         * The middle round's bytes of thread number [thread] (the higher of the two middle ones). A gate holds it beside [smallest]: what
         * the code allocates now and then, in half of the rounds or more, is in no smallest round. Rarer than that, only [all] shows it.
         */
        fun median(thread: Int): Long = perRound.map { it[thread] }.sorted().let { it[it.size / 2] }

        /**
         * All rounds' bytes of thread number [thread], for an average over their operations. Held beside [smallest] and [median]: only it sees
         * what the code allocates once in very many operations. A one-time charge is in it, so its rounds together have thousands of operations.
         */
        fun total(thread: Int): Long = perRound.sumOf { it[thread] }

        /** Each round's bytes of thread number [thread], in round order: for printing, never for a gate. */
        fun all(thread: Int): List<Long> = perRound.map { it[thread] }
    }

    /**
     * [windows] runs of [block], with every thread of [threadIds] read around each: a gate that holds a limit per thread takes
     * [Rounds.smallest] of each, so a one-time charge to any one thread in any one round moves no number. [beforeEach] and [afterEach] run
     * before each round's reading and after it, outside it (setting the round up, a drain, a check of what the round did), with the round's index.
     */
    inline fun roundsOn(
        threadIds: LongArray,
        windows: Int = WINDOWS,
        beforeEach: (Int) -> Unit = {},
        afterEach: (Int) -> Unit = {},
        block: () -> Unit,
    ): Rounds {
        require(windows >= 2) { "a gate holds the smallest of several windows, not one: $windows" }
        val before = LongArray(threadIds.size)
        val perRound = Array(windows) { LongArray(threadIds.size) }
        for (round in 0 until windows) {
            beforeEach(round)
            val recording = AllocationRecorder.recording
            for (i in threadIds.indices) before[i] = allocatedBytes(threadIds[i])
            if (recording) threadIds.forEach { AllocationRecorder.windowOpens(it) }
            block()
            val out = perRound[round]
            for (i in threadIds.indices) out[i] = allocatedBytes(threadIds[i]) - before[i]
            if (recording) threadIds.forEachIndexed { i, id -> AllocationRecorder.windowCloses(id, out[i]) }
            afterEach(round)
        }
        return Rounds(perRound)
    }

    /**
     * A round made of several windows one after the other, each kept apart (a round that fills a queue, then refuses, then drains
     * and receives: its parts differ, so each is its own number). [smallest] of a phase is the smallest of that phase over the
     * measured rounds.
     */
    class Phases(
        @PublishedApi internal val threadIds: LongArray,
        windows: Int,
        phases: Int,
        @PublishedApi internal val warm: Int,
    ) {
        @PublishedApi internal val bytes = Array(phases) { LongArray(windows) }

        @PublishedApi internal val before = LongArray(threadIds.size)

        @PublishedApi internal var round = 0

        /**
         * Measures [block] as phase number [phase] of this round, added to what the phase's earlier windows of the round held (a
         * warm-up round runs it unmeasured). With several threads the window holds all their bytes, summed.
         */
        inline fun measure(
            phase: Int,
            block: () -> Unit,
        ) {
            if (round < warm) {
                block()
            } else if (threadIds.size == 1) {
                bytes[phase][round - warm] += window(threadIds[0], block)
            } else {
                for (i in threadIds.indices) before[i] = allocatedBytes(threadIds[i])
                block()
                var spent = 0L
                for (i in threadIds.indices) spent += allocatedBytes(threadIds[i]) - before[i]
                bytes[phase][round - warm] += spent
            }
        }

        @PublishedApi internal fun next() {
            round++
        }

        /** The smallest bytes phase number [phase] allocated in any measured round. */
        fun smallest(phase: Int): Long = bytes[phase].min()

        /** The middle round's bytes of phase number [phase], as [Rounds.median]. */
        fun median(phase: Int): Long = bytes[phase].sorted().let { it[it.size / 2] }

        /** All measured rounds' bytes of phase number [phase], as [Rounds.total]. */
        fun total(phase: Int): Long = bytes[phase].sum()

        /** Each measured round's bytes of phase number [phase], in order: for printing, never for a gate. */
        fun all(phase: Int): List<Long> = bytes[phase].toList()
    }

    /** [phasesOn] over several threads: a window holds their bytes summed (a caller and the loop it drives). */
    inline fun phasesOnThreads(
        threadIds: LongArray,
        windows: Int,
        phases: Int,
        warm: Int = 0,
        round: (Phases) -> Unit,
    ): Phases {
        require(windows >= 2) { "a gate holds the smallest of several windows, not one: $windows" }
        val result = Phases(threadIds, windows, phases, warm)
        repeat(warm + windows) {
            round(result)
            result.next()
        }
        return result
    }

    /** [warm] unmeasured rounds, then [windows] measured ones, of [round], which measures its [phases] parts with [Phases.measure]. */
    inline fun phasesOn(
        threadId: Long,
        windows: Int,
        phases: Int,
        warm: Int = 0,
        round: (Phases) -> Unit,
    ): Phases {
        require(windows >= 2) { "a gate holds the smallest of several windows, not one: $windows" }
        val result = Phases(longArrayOf(threadId), windows, phases, warm)
        repeat(warm + windows) {
            round(result)
            result.next()
        }
        return result
    }

    /**
     * The smallest of windows that arrive one at a time, driven by events and not by a loop of this object's (a worker's bursts,
     * measured on the worker's own thread). A gate reads [smallest] once enough windows came.
     */
    class Tally {
        /** The fewest bytes any window measured so far allocated; [Long.MAX_VALUE] before the first. */
        var smallest: Long = Long.MAX_VALUE
            private set

        /** Measures [block] on the calling thread as one more window. */
        inline fun window(block: () -> Unit) {
            record(window(Thread.currentThread().id, block))
        }

        /**
         * Measures [block] as the thread [threadId] saw it, as one more window that counts only if [block] answers true (one that
         * sent a datagram again is dropped). Answers whether it counted.
         */
        inline fun windowIfOn(
            threadId: Long,
            block: () -> Boolean,
        ): Boolean {
            var kept = false
            val bytes = window(threadId) { kept = block() }
            if (kept) record(bytes)
            return kept
        }

        @PublishedApi internal fun record(bytes: Long) {
            smallest = minOf(smallest, bytes)
        }
    }

    /**
     * One round for a runner that decides which rounds count (`settledRounds`, which drops a round during which code was compiled):
     * the windows of [phases] parts, each added up over the round. A round holds no number a gate can read: [smallest] takes the
     * rounds the runner kept and answers the smallest of a phase, so a single round cannot be a gate.
     */
    class Round
        @PublishedApi
        internal constructor(
            private val threadId: Long,
            phases: Int,
        ) {
            @PublishedApi internal val bytes = LongArray(phases)

            /** Measures [block] as phase number [phase] of this round, added to what its earlier windows held. */
            inline fun measure(
                phase: Int = 0,
                block: () -> Unit,
            ) {
                bytes[phase] += window(threadId(), block)
            }

            @PublishedApi internal fun threadId(): Long = threadId
        }

    /** A round of [phases] parts as seen by the thread [threadId] (the caller's by default), filled by [body]. */
    inline fun roundOn(
        threadId: Long = Thread.currentThread().id,
        phases: Int = 1,
        body: (Round) -> Unit,
    ): Round {
        val round = Round(threadId, phases)
        body(round)
        return round
    }

    /** The smallest bytes phase [phase] allocated in any of [rounds], less what phase [less] allocated in the same round, if given. */
    fun smallest(
        rounds: List<Round>,
        phase: Int = 0,
        less: Int = -1,
    ): Long = rounds.minOf { it.bytes[phase] - (if (less < 0) 0L else it.bytes[less]) }

    /** What phase [phase] allocated in each of [rounds], in order: for printing, never for a gate. */
    fun all(
        rounds: List<Round>,
        phase: Int = 0,
    ): List<Long> = rounds.map { it.bytes[phase] }

    /**
     * A TOTAL, once: the bytes the calling thread allocated while [block] ran a single time. Only for a test that asserts a total
     * and not a cost per operation (a first-use cost, bytes a thing keeps, a count of objects made by one build) or that prints
     * one. Never a gate on "nothing per call": that is [smallestOf]. `scripts/CoreDefaultsCheck.java` rule X lists every file
     * that may call this, each with why.
     */
    inline fun totalOfOneRun(block: () -> Unit): Long = totalOfOneRunOn(Thread.currentThread().id, block)

    /** [totalOfOneRun] as seen by the thread [threadId]. */
    inline fun totalOfOneRunOn(
        threadId: Long,
        block: () -> Unit,
    ): Long = window(threadId, block)

    /**
     * A TOTAL since a moment, for code that cannot hand its work over as a block (a report that reads its numbers at several
     * points). The same rule as [totalOfOneRun]: a report or a total, never a gate.
     */
    class TotalMark(
        private val threadIds: LongArray,
    ) {
        private val from = LongArray(threadIds.size) { allocatedBytes(threadIds[it]) }

        /** The bytes thread number [thread] (its index in the ids given) allocated since this mark was made. */
        fun bytesSince(thread: Int): Long = allocatedBytes(threadIds[thread]) - from[thread]
    }

    /** A [TotalMark] of the threads [threadIds]. */
    fun totalMarkOn(vararg threadIds: Long): TotalMark = TotalMark(threadIds)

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
