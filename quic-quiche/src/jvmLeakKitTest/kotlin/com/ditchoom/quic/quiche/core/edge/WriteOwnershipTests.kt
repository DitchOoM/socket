@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.DatagramNegotiation
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.testkit.contract.negotiated
import com.ditchoom.io.write
import com.ditchoom.leakkit.CallerPayloads
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.forServer
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.session.QuicSessionStore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The ownership contract of QUIC's writes, against a pooled payload the caller took from the I/O pool. Bytes written to a stream
 * ([com.ditchoom.io.write]) or sent as a datagram ([com.ditchoom.quic.QuicDatagramSender.send]) are BORROWED for the call and copied
 * into the connection's own memory: accepted, refused (the direction finished, the deadline passed, a datagram too large, not
 * negotiated, the connection ended) or cancelled mid-write, the payload is still the caller's, intact, out of the pool once, freed
 * once by the caller. Segments are TAKEN at the call, whatever the outcome: the library returns their run, once, even when the
 * stream's queue kept it as it lay until the peer had it.
 *
 * The server never reads, so a stream write of enough bytes parks on the peer's flow control.
 */
class WriteOwnershipTests {
    private val payloads = CallerPayloads()
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private fun withStream(body: suspend CoroutineScope.(QuicConnection, QuicSendStream) -> Unit) =
        recordedBlocking {
            skipOnMissingNativeLib(WriteOwnershipTests::class) {
                withCoreServer(realClock, onConnection = { }) { server ->
                    val connection = connectCore(realClock, server.port, loops = loops).connection.public()
                    val send = connection.open().getOrElse { throw AssertionError("no stream was opened: $it") }.send
                    try {
                        body(connection, send)
                    } finally {
                        connection.abort(QuicAppErrorCode(0))
                    }
                }
            }
        }

    private fun withDatagrams(
        negotiated: Boolean,
        body: suspend (QuicConnection) -> Unit,
    ) = recordedBlocking {
        skipOnMissingNativeLib(WriteOwnershipTests::class) {
            val options =
                if (negotiated) {
                    coreTestOptions.withDatagrams(DatagramSupport.Enabled()).withSessionStore(QuicSessionStore.NotKept)
                } else {
                    coreTestOptions
                }
            withCoreServer(realClock, options = options.forServer(), onConnection = { }) { server ->
                val connection = connectCore(realClock, server.port, loops = loops, options = options).connection.public()
                try {
                    body(connection)
                } finally {
                    connection.abort(QuicAppErrorCode(0))
                }
            }
        }
    }

    private fun Outcome<Unit, Failure>.isOk(): Boolean = fold({ true }, { false })

    // ---- stream bytes: borrowed ----

    @Test
    fun anAcceptedStreamWriteLeavesThePayloadWithTheCaller() =
        withStream { _, send ->
            val payload = payloads.payload(SMALL)
            assertTrue(send.write(payload).isOk(), "the write was refused")
            assertEquals(0, payload.remaining(), "an accepted write moves the cursor past what it queued")
            payloads.assertStillTheCallers("accepted stream write", payload, SMALL)
            payloads.giveBack(payload)
            payloads.assertAllBack("accepted stream write")
        }

    @Test
    fun aWriteAfterOurFinishIsRefusedAndThePayloadStaysWithTheCaller() =
        withStream { _, send ->
            assertTrue(send.closeWrite().isOk(), "the finish was refused")
            val payload = payloads.payload(SMALL)
            val refused = send.write(payload).fold({ null }, { it })
            assertEquals(End.WeFinished, refused, "a write after our finish")
            payloads.assertStillTheCallers("refused stream write", payload, SMALL)
            payloads.giveBack(payload)
            payloads.assertAllBack("refused stream write")
        }

    @Test
    fun aStreamWriteWhoseDeadlinePassedLeavesThePayloadWithTheCaller() =
        withStream { _, send ->
            val payload = payloads.payload(BIG)
            val refused =
                withTimeoutOrNull(GUARD) {
                    var why: Any? = null
                    while (why == null) {
                        payload.position(0)
                        send.write(payload, Deadline.Within(DEADLINE)).fold({ }, { why = it })
                    }
                    why
                }
            assertIs<DeadlinePassed>(refused, "the write the peer never made room for")
            payloads.assertStillTheCallers("deadline-passed stream write", payload, BIG)
            payloads.giveBack(payload)
            payloads.assertAllBack("deadline-passed stream write")
        }

    @Test
    fun aCancelledStreamWriteLeavesThePayloadWithTheCaller() =
        withStream { _, send ->
            val payload = payloads.payload(BIG)
            val writing =
                launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    while (true) {
                        payload.position(0)
                        send.write(payload).fold({ }, { return@launch })
                    }
                }
            withTimeoutOrNull(PARKED) { writing.join() }
            writing.cancelAndJoin()
            payloads.assertStillTheCallers("cancelled stream write", payload, BIG)
            payloads.giveBack(payload)
            payloads.assertAllBack("cancelled stream write")
        }

    // ---- stream segments: taken ----

    @Test
    fun segmentsAcceptedByAStreamAreTheLibrarysToGiveBack() =
        withStream { connection, send ->
            // A run of at least the queue's adopt size is kept where it lies until the peer has it: the case that holds the pool's run longest.
            assertTrue(send.write(payloads.segments(ADOPTED)).isOk(), "the write was refused")
            connection.abort(QuicAppErrorCode(0))
            payloads.assertTheLibraryGaveBack("accepted segments")
        }

    @Test
    fun segmentsRefusedByAStreamAreStillTheLibrarysToGiveBack() =
        withStream { _, send ->
            assertTrue(send.closeWrite().isOk(), "the finish was refused")
            val refused = send.write(payloads.segments(ADOPTED)).fold({ null }, { it })
            assertEquals(End.WeFinished, refused, "a write after our finish")
            payloads.assertTheLibraryGaveBack("refused segments")
        }

    @Test
    fun segmentsWhoseStreamWriteWasCancelledAreStillTheLibrarysToGiveBack() =
        withStream { connection, send ->
            val writing =
                launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                    while (true) {
                        send.write(payloads.segments(ADOPTED)).fold({ }, { return@launch })
                    }
                }
            withTimeoutOrNull(PARKED) { writing.join() }
            writing.cancelAndJoin()
            connection.abort(QuicAppErrorCode(0))
            payloads.assertTheLibraryGaveBack("cancelled segments")
        }

    // ---- datagrams: borrowed, copied ----

    @Test
    fun aQueuedDatagramLeavesThePayloadWithTheCaller() =
        withDatagrams(negotiated = true) { connection ->
            val payload = payloads.payload(SMALL)
            assertSame(DatagramSend.Sent, connection.datagrams.negotiated().send(payload))
            payloads.assertStillTheCallers("queued datagram", payload, SMALL)
            payloads.giveBack(payload)
            payloads.assertAllBack("queued datagram")
        }

    @Test
    fun aDatagramTooLargeIsRefusedAndThePayloadStaysWithTheCaller() =
        withDatagrams(negotiated = true) { connection ->
            val payload = payloads.payload(TOO_LARGE)
            assertSame(DatagramSend.Dropped.TooBig, connection.datagrams.negotiated().send(payload))
            payloads.assertStillTheCallers("too large datagram", payload, TOO_LARGE)
            payloads.giveBack(payload)
            payloads.assertAllBack("too large datagram")
        }

    @Test
    fun aDatagramNobodyNegotiatedHasNoEndpointToSendOnAndThePayloadStaysWithTheCaller() =
        withDatagrams(negotiated = false) { connection ->
            val payload = payloads.payload(SMALL)
            assertSame(DatagramNegotiation.NotNegotiated, connection.datagrams)
            payloads.assertStillTheCallers("not negotiated datagram", payload, SMALL)
            payloads.giveBack(payload)
            payloads.assertAllBack("not negotiated datagram")
        }

    @Test
    fun aDatagramOnAnEndedConnectionIsRefusedAndThePayloadStaysWithTheCaller() =
        withDatagrams(negotiated = true) { connection ->
            connection.abort(QuicAppErrorCode(0))
            val payload = payloads.payload(SMALL)
            assertSame(DatagramSend.Dropped.Closed, connection.datagrams.negotiated().send(payload))
            payloads.assertStillTheCallers("ended connection datagram", payload, SMALL)
            payloads.giveBack(payload)
            payloads.assertAllBack("ended connection datagram")
        }

    private companion object {
        const val SMALL = 64

        /** Past the stream queue's copy chunk, so [com.ditchoom.io.write] of segments adopts the run instead of copying it. */
        const val ADOPTED = 64 * 1024
        const val BIG = 64 * 1024
        const val TOO_LARGE = 16 * 1024
        val DEADLINE = 300.milliseconds
        val PARKED = 2.seconds
        val GUARD = 60.seconds
    }
}
