package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Utf8Check
import com.ditchoom.buffer.Utf8Checked
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.message.Boundary
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.call.StreamState
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The inbox has two kinds of waiter, the receiver and whoever waits for the end (close). Each test forces one order of
 * parking and waking on a single thread, so a lost wake-up shows as a coroutine that never completed.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class WsInboxTest {
    private fun inboxOf(
        capacity: Int,
        first: Long = 0L,
    ) = Inbox(capacity, 1L shl 20, BufferFactory.managed(), { }, first)

    private val gone = End.Threw(IllegalStateException("gone"))

    private fun <R> Outcome<R, Failure>.endOrNull(): Failure? = fold({ null }, { it })

    @Test
    fun theEndWakesTheReceiverAndTheCloserWhichBothWait() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            var read: Outcome<Unit, Failure>? = null
            var ended: End? = null
            val reader = launch { read = inbox.receive { } }
            val closer = launch { ended = inbox.awaitEnd() }
            inbox.end(gone)
            assertTrue(reader.isCompleted, "the receiver is still parked after the end")
            assertTrue(closer.isCompleted, "the closer is still parked after the end")
            assertEquals(gone, ended)
            assertEquals(gone, read?.endOrNull())
        }

    @Test
    fun aMessageOfferedWhileTheCloserWaitsStillReachesTheReceiver() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            val reader = launch { inbox.receive { } }
            val closer = launch { inbox.awaitEnd() }
            inbox.offer(WsKind.Text, Long.MIN_VALUE, Boundary.End, LaneWake { })
            assertTrue(reader.isCompleted, "a message offered while the closer waits never reached the receiver")
            assertFalse(closer.isCompleted)
            inbox.end(gone)
            assertTrue(closer.isCompleted)
        }

    @Test
    fun aCancelledReceiverLeavesTheCloserItsEnd() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            val reader = launch { inbox.receive { } }
            var ended: End? = null
            val closer = launch { ended = inbox.awaitEnd() }
            reader.cancel()
            inbox.end(gone)
            assertTrue(closer.isCompleted)
            assertEquals(gone, ended)
        }

    @Test
    fun aCancelledCloserLeavesTheReceiverItsEnd() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            var read: Outcome<Unit, Failure>? = null
            val reader = launch { read = inbox.receive { } }
            val closer = launch { inbox.awaitEnd() }
            closer.cancel()
            inbox.end(gone)
            assertTrue(reader.isCompleted, "the receiver never woke")
            assertEquals(gone, read?.endOrNull())
        }

    @Test
    fun twoClosersBothSeeTheEnd() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            val seen = mutableListOf<End>()
            val first = launch { seen += inbox.awaitEnd() }
            val second = launch { seen += inbox.awaitEnd() }
            inbox.end(gone)
            assertTrue(first.isCompleted && second.isCompleted, "one of two closers never woke")
            assertEquals<List<End>>(listOf(gone, gone), seen)
        }

    @Test
    fun anEndBeforeAnyoneWaitsIsSeenAtOnce() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            inbox.end(gone)
            assertEquals(gone, inbox.awaitEnd())
            assertEquals(gone, inbox.receive { }.endOrNull())
        }

    @Test
    fun theFirstEndStandsAndTheStateReportsIt() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            inbox.end(gone)
            inbox.end(End.Threw(IllegalStateException("late")))
            assertEquals(gone, inbox.awaitEnd())
            assertEquals(gone, assertIs<StreamState.Ended>(inbox.state.value).end)
        }

    @Test
    fun messagesQueuedBeforeTheEndAreStillReceived() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            inbox.offer(WsKind.Binary, Long.MIN_VALUE, Boundary.End, LaneWake { })
            inbox.end(gone)
            assertEquals<WsKind?>(WsKind.Binary, inbox.receive { it.kind }.fold({ it }, { null }))
            assertEquals(gone, inbox.receive { }.endOrNull())
        }

    @Test
    fun theIndexKeepsCountingPastTheIntRange() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4, Int.MAX_VALUE.toLong() - 3)
            repeat(10) {
                assertTrue(inbox.offer(WsKind.Text, Long.MIN_VALUE, Boundary.End, LaneWake { }), "offer $it refused")
                assertEquals(WsKind.Text, inbox.receive { m -> m.kind }.fold({ it }, { null }))
            }
            repeat(4) { assertTrue(inbox.offer(WsKind.Binary, Long.MIN_VALUE, Boundary.End, LaneWake { })) }
            assertFalse(inbox.offer(WsKind.Binary, Long.MIN_VALUE, Boundary.End, LaneWake { }))
        }

    /** A proof that covers [n] bytes, as the buffer library makes one: by checking [n] well-formed bytes. */
    private fun proofFor(n: Int): Utf8Checked {
        val bytes = BufferFactory.managed().allocate(n.bytes)
        repeat(n) { bytes.writeByte(0x61) }
        bytes.resetForRead()
        return (Utf8Checked.of(bytes, 0, n) as Utf8Check.Valid).proof
    }

    @Test
    fun aProofForOtherBytesIsNotAcceptedForATextMessage() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            // The message is empty; the proof covers 3 bytes, as if it had been made for some other message.
            inbox.offer(WsKind.Text, Long.MIN_VALUE, Boundary.End, LaneWake { }, proofFor(3))
            assertFailsWith<IllegalStateException> { inbox.receive { it.text() } }
        }

    @Test
    fun aProofForOtherBytesIsNotAcceptedForCheckedUtf8Bytes() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            inbox.offer(WsKind.Text, Long.MIN_VALUE, Boundary.End, LaneWake { }, proofFor(3))
            assertFailsWith<IllegalStateException> { inbox.receive { it.utf8() } }
        }

    @Test
    fun aTextMessageOfferedWithNoProofIsNotDecodedAsChecked() =
        runTest(UnconfinedTestDispatcher()) {
            val inbox = inboxOf(4)
            // An empty message with the empty proof is the one case that does cover exactly its bytes.
            inbox.offer(WsKind.Text, Long.MIN_VALUE, Boundary.End, LaneWake { })
            assertEquals("", inbox.receive { it.text() }.fold({ it }, { null }))
        }
}
