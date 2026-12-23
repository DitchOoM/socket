@file:OptIn(ExperimentalIoApi::class)

package com.ditchoom.io.testkit

import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.heldUntilReturned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.suspendCoroutine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** [cancelledAtEveryStep] passes an open that closes what it does not answer, and names the step of one that does not. */
class CancelAtEveryStepTests {
    private class Socket {
        var ends = 0
            private set

        val open: Boolean get() = ends == 0

        fun end() {
            ends++
        }
    }

    /** An open written as [opening], in a world that knows every socket made. */
    private class Case(
        private val opening: suspend (made: () -> Socket) -> Socket,
    ) : OpenCase<Socket> {
        private val sockets = ArrayList<Socket>()

        override suspend fun open(): Socket = opening { Socket().also { sockets += it } }

        override suspend fun close(opened: Socket) {
            opened.end()
        }

        override fun leftOpen(): List<String> = sockets.filter { it.open }.map { "a socket" }

        override fun endedTwice(): List<String> = sockets.filter { it.ends > 1 }.map { "a socket" }
    }

    private suspend fun TestScope.whatIsFoundIn(opening: suspend (made: () -> Socket) -> Socket): String =
        whatIsFoundOn { _, made -> opening(made) }

    private suspend fun TestScope.whatIsFoundOn(opening: suspend (on: CoroutineDispatcher, made: () -> Socket) -> Socket): String =
        assertFailsWith<AssertionError> { cancelledAtEveryStep { on -> Case { made -> opening(on, made) } }.let { } }.message.orEmpty()

    private fun assertFinds(
        expected: String,
        found: String,
    ) = assertTrue(expected in found, found)

    @Test
    fun anOpenThatHoldsWhatItMadeUntilItIsReturnedPasses() =
        runTest {
            val steps =
                cancelledAtEveryStep {
                    Case { made ->
                        heldUntilReturned<Socket, Socket>({ it.end() }) { hold ->
                            delay(5.milliseconds)
                            withTimeout(1.seconds) { made().also { hold(it) }.also { delay(5.milliseconds) } }
                        }
                    }
                }
            assertEquals(3, steps, "the start and the two waits")
        }

    @Test
    fun aWaitAfterTheSocketWasMadeIsFound() =
        runTest {
            assertFinds("cancelled after step 1: still open: a socket", whatIsFoundIn { made -> made().also { delay(5.milliseconds) } })
        }

    /** The maker has answered and the caller has not run yet: only a cancel between the two loses the socket. */
    @Test
    fun aSocketLostBetweenItsMakerAndItsCallerIsFound() =
        runTest {
            val maker: CoroutineScope = backgroundScope
            val found = whatIsFoundOn { on, made -> maker.async(on) { made() }.await() }
            assertFinds("cancelled before step 2: still open: a socket", found)
        }

    /** NonCancellable alone shields a block and its answer. */
    @Test
    fun aSocketMadeUnderNonCancellableAloneIsNotLost() =
        runTest { assertEquals(1, cancelledAtEveryStep { Case { made -> withContext(NonCancellable) { made() } } }) }

    @Test
    fun aWorldThatWakesTheOpenFromAnotherDispatcherIsRefused() =
        runTest {
            val other: CoroutineDispatcher = StandardTestDispatcher(testScheduler)
            assertFinds("start everything on `on`", whatIsFoundIn { made -> withContext(other) { made() } })
            val maker: CoroutineScope = backgroundScope
            assertFinds("start everything on `on`", whatIsFoundIn { made -> maker.async { made() }.await() })
        }

    @Test
    fun aSocketEndedTwiceIsFound() =
        runTest {
            val found =
                whatIsFoundIn { made ->
                    val socket = made()
                    try {
                        socket.also { delay(5.milliseconds) }
                    } catch (cancelled: CancellationException) {
                        socket.end()
                        socket.end()
                        throw cancelled
                    }
                }
            assertFinds("cancelled after step 1: ended twice: a socket", found)
        }

    @Test
    fun aCoroutineThatOutlivesTheOpenIsFound() =
        runTest {
            val keepers: CoroutineScope = backgroundScope
            val found =
                whatIsFoundOn { on, made ->
                    keepers.launch(on + CoroutineName("keeper")) { awaitCancellation() }.let { }
                    made().also { socket ->
                        try {
                            delay(5.milliseconds)
                        } catch (cancelled: CancellationException) {
                            socket.end()
                            throw cancelled
                        }
                    }
                }
            assertFinds("cancelled after step 1: still running: keeper", found)
            assertFinds("not cancelled: still running: keeper", found)
        }

    /** Started where it runs at once and waits: no turn of it was ever dispatched here, so only the job tree knows it. */
    @Test
    fun aCoroutineThatStartedUndispatchedAndNeverHadATurnIsFound() =
        runTest {
            val keepers: CoroutineScope = backgroundScope
            val found =
                whatIsFoundOn { _, made ->
                    keepers.launch(start = CoroutineStart.UNDISPATCHED) { awaitCancellation() }.let { }
                    made()
                }
            assertFinds("not cancelled: still running: ", found)
        }

    @Test
    fun aCoroutineOnTheUnconfinedDispatcherIsFound() =
        runTest {
            val keepers: CoroutineScope = backgroundScope
            val found =
                whatIsFoundOn { _, made ->
                    keepers.launch(Dispatchers.Unconfined) { awaitCancellation() }.let { }
                    made()
                }
            assertFinds("not cancelled: still running: ", found)
        }

    /**
     * Cancelled, and waiting for ever in a suspension that cancellation does not end: not active, not over. It has no other job below it (a
     * `withContext(NonCancellable)` block would be a second job, active and found on its own, so that this test passed also when only active jobs
     * were looked at).
     */
    @Test
    fun aCoroutineThatWasCancelledAndDoesNotEndIsFound() =
        runTest {
            val keepers: CoroutineScope = backgroundScope
            val found =
                whatIsFoundOn { on, made ->
                    val keeper =
                        keepers.launch(on + CoroutineName("keeper")) {
                            try {
                                awaitCancellation()
                            } finally {
                                suspendCoroutine<Unit> { }
                            }
                        }
                    // Once the keeper waits: a job cancelled before its first turn never runs its block.
                    made().also {
                        delay(5.milliseconds)
                        keeper.cancel()
                    }
                }
            assertFinds("not cancelled: still running: keeper", found)
        }

    /** A wait on a dispatcher with no `Delay` is real time, which the virtual two minutes never reach. */
    @Test
    fun anOpenThatWaitsOnADispatcherWithoutDelayIsToldTheCause() =
        runTest {
            val found = whatIsFoundIn { made -> withContext(Dispatchers.Unconfined) { delay(1.hours) }.let { made() } }
            assertFinds("not cancelled: the open has not ended after 2m: nothing in it asked the dispatcher for a delay", found)
            assertFinds("no `Delay`", found)
        }

    @Test
    fun anOpenThatGoesOnWithoutItsCallerIsFound() =
        runTest {
            val found = whatIsFoundIn { made -> withContext(NonCancellable) { delay(10.minutes) }.let { made() } }
            assertFinds("cancelled after step 1: the open has not ended after 2m", found)
        }

    @Test
    fun anOpenThatNeverEndsIsFound() =
        runTest {
            assertFinds("not cancelled: the open has not ended after 2m", whatIsFoundIn { awaitCancellation() })
        }
}
