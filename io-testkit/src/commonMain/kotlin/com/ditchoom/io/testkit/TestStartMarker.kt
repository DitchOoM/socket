package com.ditchoom.io.testkit

import com.ditchoom.outcome.Value
import kotlin.concurrent.atomics.AtomicReference

/**
 * Where the test that started last was started, so a check that finds something an earlier test left behind can name that test and
 * never a wrong one. Every test entry point of the kits records here: a contract run starts with [record], and a run of a suite's
 * own (a `runTest` wrapper) calls it the same way. A test that starts without recording leaves the marker at the one before it:
 * [describe] says so in its text, so the reader knows the name is the last one *recorded*.
 */
object TestStartMarker {
    /** What the marker holds: nothing yet, or the frames of the entry point's caller. */
    sealed interface Start {
        /** No test of this run has recorded its start. */
        data object None : Start

        /** The last recorded start: [frames] are the first lines of the stack of the call, which name the test method. */
        @Value
        class At(
            val frames: String,
        ) : Start
    }

    private val last = AtomicReference<Start>(Start.None)

    /** The marker as it is now. */
    fun current(): Start = last.load()

    /**
     * Records that a test starts, with [site] made by the entry point before its coroutine begins (inside it the frames name the
     * machinery, not the test that called).
     */
    fun record(site: Throwable) {
        last.store(
            Start.At(
                site
                    .stackTraceToString()
                    .lines()
                    .take(FRAMES)
                    .joinToString("\n"),
            ),
        )
    }

    /** The marker in words for a failure report. */
    fun describe(): String =
        when (val start = last.load()) {
            Start.None -> "No test of this run recorded its start, so which one ran last is not known."
            is Start.At ->
                "The last test that recorded its start was started at\n${start.frames}\n" +
                    "(a test that runs through an entry point that does not record leaves this one in place: a later test may be the one that ran last)"
        }

    private const val FRAMES = 8
}
