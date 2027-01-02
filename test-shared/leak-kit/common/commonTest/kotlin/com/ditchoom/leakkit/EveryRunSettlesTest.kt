package com.ditchoom.leakkit

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** The wait of [everyRunComesBack] on a controlled clock and a scripted pool: the order of its samples is the test's. */
class EveryRunSettlesTest {
    private val out = mapOf(65536 to 1)

    /** Everything back at one sample, a run borrowed for a moment at the next: the first is the verdict, the borrow was no leak. */
    @Test
    fun aBorrowAfterTheRunsWereAllBackIsNotJudged() =
        runTest {
            val samples = ArrayDeque(listOf(out, emptyMap(), out))
            assertEquals(emptyMap(), settled(10.seconds, { samples.removeFirst() }) { it.isEmpty() })
            assertEquals(listOf(out), samples.toList(), "nothing was sampled after the verdict")
        }

    /** A run that stays out for the whole wait is the verdict, and the wait ended at its bound on the clock. */
    @Test
    fun aRunThatStaysOutIsTheVerdictAtTheBound() =
        runTest {
            assertEquals(out, settled(10.seconds, { out }) { it.isEmpty() })
            assertEquals(10_000L, testScheduler.currentTime)
        }
}
