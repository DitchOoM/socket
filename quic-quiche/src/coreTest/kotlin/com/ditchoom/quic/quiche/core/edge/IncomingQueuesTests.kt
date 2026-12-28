package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.chunk.InlineRun
import com.ditchoom.quic.QuicCloseCircumstance
import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.conn.Arrival
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * A stream the peer opened has one owner: the queue, or the acceptor that returned with it. An acceptor that is cancelled after a stream woke it
 * and before it ran has none, so the stream is the next acceptor's. The test's dispatcher runs nothing until it is told: that is the order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class IncomingQueuesTests {
    private val queues = IncomingQueues()

    private fun open(id: Long) = queues.offer(PeerStream(id, Arrival.Confirmed))

    private fun ended() = closeOf(ConnEnd.ByLocal(QuicError.NoError), QuicCloseCircumstance.Ended)

    private fun TestScope.accepting(handled: Handled) = async { queues.receive(handled).id }

    private fun cancelledAsItIsWoken(
        handled: Handled,
        id: Long,
    ) = recordedTest {
        val first = accepting(handled)
        runCurrent()
        open(id)
        first.cancel()
        runCurrent()
        val second = accepting(handled)
        runCurrent()
        assertTrue(second.isCompleted, "stream $id was lost with the acceptor that was cancelled")
        assertEquals(id, second.await())
    }

    @Test
    fun aBidirectionalStreamStaysWhenItsAcceptorIsCancelled() = cancelledAsItIsWoken(Handled.Bidirectional, BIDI)

    @Test
    fun aUnidirectionalStreamStaysWhenItsAcceptorIsCancelled() = cancelledAsItIsWoken(Handled.Unidirectional, UNI)

    @Test
    fun aStreamOfEitherKindStaysWhenItsAcceptorIsCancelled() = cancelledAsItIsWoken(Handled.Both, BIDI)

    /** An acceptor that finds a stream at every accept has other work of its thread run in between, whichever kinds it takes. */
    @Test
    fun anAcceptorThatNeverWaitsGivesOtherWorkItsTurn() {
        for (handled in Handled.entries) {
            recordedTest {
                val streams = IncomingQueues()
                val first = if (handled == Handled.Unidirectional) UNI else BIDI
                repeat(MANY) { streams.offer(PeerStream(first + KINDS * it, Arrival.Confirmed)) }
                var accepted = 0
                var atTheirTurn = 0
                launch { atTheirTurn = accepted }
                repeat(MANY) { assertEquals(first + KINDS * accepted++, streams.receive(handled).id) }
                assertTrue(atTheirTurn in 1..InlineRun.LONGEST, "$handled: $atTheirTurn were accepted before other work had its turn")
            }
        }
    }

    /** One stream, two acceptors, and the one that was woken is cancelled: the other one is told. */
    @Test
    fun anAcceptorThatIsCancelledPassesTheWordOn() {
        for (handled in Handled.entries) {
            recordedTest {
                val id = if (handled == Handled.Unidirectional) UNI else BIDI
                val first = accepting(handled)
                val second = accepting(handled)
                runCurrent()
                open(id)
                first.cancel()
                runCurrent()
                assertTrue(second.isCompleted, "$handled: a stream waits, and so does an acceptor")
                assertEquals(id, second.await())
            }
        }
    }

    /** What an application writes: an accept with a time limit, again and again. The limit passes at the instant the stream comes. */
    @Test
    fun aStreamThatComesAsTheTimeIsUpIsTheNextAccepts() =
        recordedTest {
            val first = async { withTimeoutOrNull(10.milliseconds) { queues.receive(Handled.Bidirectional).id } ?: NONE }
            runCurrent()
            testScheduler.advanceTimeBy(10.milliseconds)
            open(BIDI)
            runCurrent()
            val second = async { withTimeoutOrNull(10.milliseconds) { queues.receive(Handled.Bidirectional).id } ?: NONE }
            runCurrent()
            assertTrue(second.isCompleted, "the stream was lost with the accept whose time was up")
            assertEquals(listOf(NONE, BIDI), listOf(first.await(), second.await()))
        }

    @Test
    fun streamsAreAcceptedInTheirOrderAndTheEndComesAfterThem() =
        recordedTest {
            open(BIDI)
            open(BIDI + 4)
            open(UNI)
            queues.close(ended())
            assertEquals(BIDI, queues.receive(Handled.Bidirectional).id)
            assertEquals(BIDI + 4, queues.receive(Handled.Both).id)
            assertEquals(UNI, queues.receive(Handled.Both).id)
            for (handled in Handled.entries) assertFailsWith<QuicCloseException> { queues.receive(handled) }
        }

    /** Every acceptor that waits hears the end, not only the first. */
    @Test
    fun theEndWakesEveryAcceptor() =
        recordedTest {
            val waiting =
                Handled.entries.flatMap { handled ->
                    List(2) { async { runCatching { queues.receive(handled) }.exceptionOrNull() } }
                }
            runCurrent()
            queues.close(ended())
            runCurrent()
            assertTrue(waiting.all { it.isCompleted }, "an acceptor sleeps after the end")
        }

    private companion object {
        const val MANY = 10_000

        /** The ids of one kind are this far apart. */
        const val KINDS = 4L
        const val BIDI = 1L
        const val UNI = 3L
        const val NONE = -1L
    }
}
