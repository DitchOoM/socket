package com.ditchoom.tcp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A timer the test fires by hand: every order of the deadline, the completion and the cancel is chosen, not raced. */
private class ManualTimer : DeadlineTimer {
    class Armed(
        val delayNanos: Long,
        val action: Runnable,
    ) : DisposableHandle {
        var disposed = false

        override fun dispose() {
            disposed = true
        }

        /** The timer thread's firing: runs the action whether or not it was disposed, as a late fire can. */
        fun fire() = action.run()
    }

    val armed = mutableListOf<Armed>()

    override fun arm(
        delayNanos: Long,
        action: Runnable,
    ): DisposableHandle = Armed(delayNanos, action).also { armed += it }
}

class DeadlineWaitTests {
    private val timer = ManualTimer()
    private val source = CompletableDeferred<String>()

    @Test
    fun theCompletionWinsAndLetsGoOfTheDeadline() =
        runTestNoTimeSkipping {
            val wait = async(start = CoroutineStart.UNDISPATCHED) { source.awaitWithin(5.seconds, timer) }
            assertEquals(1, timer.armed.size)
            assertEquals(5_000_000_000L, timer.armed[0].delayNanos)
            source.complete("bytes")
            val result = wait.await()
            assertIs<WithinDeadline.Completed<String>>(result)
            assertEquals("bytes", result.value)
            assertTrue(timer.armed[0].disposed, "the answered wait lets go of its deadline")
        }

    @Test
    fun theDeadlineWinsAndLeavesTheValueForTheNextWait() =
        runTestNoTimeSkipping {
            val wait = async(start = CoroutineStart.UNDISPATCHED) { source.awaitWithin(5.seconds, timer) }
            timer.armed[0].fire()
            assertEquals(WithinDeadline.Expired, wait.await())
            // The late completion is the next wait's: nothing of the first touches it.
            source.complete("late")
            val next = source.awaitWithin(5.seconds, timer)
            assertIs<WithinDeadline.Completed<String>>(next)
            assertEquals("late", next.value)
            assertEquals(1, timer.armed.size, "a deferred already complete arms nothing")
        }

    @Test
    fun theCancelWinsAndLetsGoOfTheDeadlineAndTheWatch() =
        runTestNoTimeSkipping {
            val wait = async(start = CoroutineStart.UNDISPATCHED) { source.awaitWithin(5.seconds, timer) }
            wait.cancelAndJoin()
            assertTrue(timer.armed[0].disposed)
            // Both losers arrive late and answer nothing.
            timer.armed[0].fire()
            source.complete("after the cancel")
            yield()
            assertTrue(wait.isCancelled)
        }

    @Test
    fun aDeadlineThatFiresAfterTheWaitWasAnsweredNeverTouchesTheNextWait() =
        runTestNoTimeSkipping {
            val first = async(start = CoroutineStart.UNDISPATCHED) { source.awaitWithin(5.seconds, timer) }
            timer.armed[0].fire()
            assertEquals(WithinDeadline.Expired, first.await())
            val second = async(start = CoroutineStart.UNDISPATCHED) { source.awaitWithin(5.seconds, timer) }
            assertEquals(2, timer.armed.size)
            // The first wait's deadline fires again, late: the second wait is still waiting.
            timer.armed[0].fire()
            assertTrue(second.isActive, "a late fire of the first wait's deadline answered the second wait")
            source.complete("second's own")
            assertEquals("second's own", (second.await() as WithinDeadline.Completed<String>).value)
        }

    @Test
    fun aCompletionAfterTheDeadlineAnswersNothingTwice() =
        runTestNoTimeSkipping {
            val wait = async(start = CoroutineStart.UNDISPATCHED) { source.awaitWithin(5.seconds, timer) }
            timer.armed[0].fire()
            source.complete("x")
            assertEquals(WithinDeadline.Expired, wait.await())
        }

    @Test
    fun aDeferredThatFailedAnswersItsFailure() =
        runTestNoTimeSkipping {
            val wait = async(start = CoroutineStart.UNDISPATCHED) { runCatching { source.awaitWithin(5.seconds, timer) } }
            source.completeExceptionally(IllegalStateException("boom"))
            assertTrue(wait.await().exceptionOrNull() is IllegalStateException)
            assertTrue(timer.armed[0].disposed)
        }

    @Test
    fun aCompleteDeferredIsAnsweredAtOnceWithNothingArmed() =
        runTestNoTimeSkipping {
            source.complete("ready")
            val result = source.awaitWithin(5.seconds, timer)
            assertIs<WithinDeadline.Completed<String>>(result)
            assertEquals(0, timer.armed.size)
        }
}
