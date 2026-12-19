package com.ditchoom.io.loop.testkit

import kotlinx.coroutines.runBlocking
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The barrier a test waits on in place of a counter. The loop's work here raises a count first and does its effect after (as a
 * loop's copy does: the count rises inside the copy, before the copy is queued for the caller), and holds between the two so the
 * order is forced, not hoped for.
 */
class LoopTurnTests {
    private val effect = AtomicBoolean(false)
    private val count = AtomicInteger(0)
    private val countRaised = CountDownLatch(1)
    private val finish = CountDownLatch(1)

    private fun loop(): ReferenceLoop = ReferenceLoop(SpinPoller()).started()

    private fun handOverTheCountThenEffect(loop: ReferenceLoop) {
        loop
            .work({
                count.incrementAndGet()
                countRaised.countDown()
                finish.await()
                effect.set(true)
            }, {})
            .hand()
    }

    @Test
    fun waitingOnTheCounterReleasesTheCallerBeforeTheEffect() {
        val loop = loop()
        try {
            handOverTheCountThenEffect(loop)
            assertTrue(countRaised.await(10, TimeUnit.SECONDS))
            // The red proof of the old wait: the count is up and the effect is not, so a caller released by the count acts too early.
            assertEquals(1, count.get())
            assertFalse(effect.get(), "the count rose before the effect: a wait on the count is not a wait on the effect")
        } finally {
            finish.countDown()
            loop.stop()
        }
    }

    @Test
    fun theLoopTurnReleasesTheCallerOnlyAfterTheEffect() {
        val loop = loop()
        try {
            handOverTheCountThenEffect(loop)
            assertTrue(countRaised.await(10, TimeUnit.SECONDS))
            val mark = loop.turn()
            assertFalse(mark.reached, "the loop is still inside the work: the turn has not come")
            finish.countDown()
            assertEquals(Turn.Ran, runBlocking { mark.await() })
            assertTrue(effect.get(), "after the turn the work before it is done")
        } finally {
            finish.countDown()
            loop.stop()
        }
    }

    @Test
    fun theBlockingFormAnswersTheSameTurn() {
        val loop = loop()
        try {
            handOverTheCountThenEffect(loop)
            assertTrue(countRaised.await(10, TimeUnit.SECONDS))
            val mark = loop.turn()
            finish.countDown()
            assertEquals(Turn.Ran, mark.awaitBlocking(30.seconds))
            assertTrue(effect.get())
        } finally {
            finish.countDown()
            loop.stop()
        }
    }

    @Test
    fun aMarkerHandedToAStoppedLoopAnswersLoopGoneAndDoesNotHang() {
        val loop = loop()
        loop.stop()
        assertEquals(Turn.LoopGone, runBlocking { loop.turn().await() })
    }
}
