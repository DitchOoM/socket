package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.QuicByteStream
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.udp.NativeBytes
import com.ditchoom.quic.quiche.core.udp.ReadAddress
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.writeFully
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * The takeback a cancelled caller hands the connection is forced to arrive at the moments that matter, on a real core
 * client and server on virtual time: after the operation answered and before its caller took the answer, and long after,
 * while the same work runs the next operation. A cancellation that lost the race to the answer changes nothing, and
 * never reaches the operation that follows.
 */
class HandedWorkTakebackVirtualTests {
    private val options =
        QuicOptions(
            applicationProtocols = listOf(ApplicationProtocol("test")),
            peerVerification = PeerVerification.Skipped,
            idleTimeout = IdleTimeout.After(30.seconds),
            pmtuDiscovery = PmtuDiscovery.Off,
        )

    @Test
    fun aWriteCancelledAfterItAnsweredStaysWrittenAndALateTakebackNeverReachesTheNextWrite() =
        VirtualPair.with(options) { pair ->
            val client = pair.client.connection
            val stream = client.openStream()
            val first = write(pair, client.newWriteOp(stream.streamId), stream)
            val firstTurn = first.turn()

            // The cancellation reaches the connection after the answer landed and before the caller took it.
            first.withdraw(firstTurn)
            pair.runFor(pair.oneWay)
            assertEquals(WriteAnswer.Written, first.settled(), "an answered write is not cancelled by a cancellation that came later")
            first.finished()

            // The same work runs the next write; the takeback of the first reaches the connection while it is out.
            val buffer = oneByte()
            assertEquals(Owned.Got, first.claim(), "an op whose answer was taken is idle")
            val second = client.submittedBytes(first, stream.streamId, buffer, addressOf(buffer), WriteEnd.More, 1.hours)
            assertSame(first, second, "the stream's one write op runs its next write")
            assertEquals(Owned.Busy, first.claim(), "an op with a write out is not given to another caller")
            second.withdraw(firstTurn)
            pair.runFor(pair.oneWay)
            assertEquals(WriteAnswer.Written, second.settled(), "a takeback of the write before never reaches this one")
            second.finished()
            buffer.freeIfNeeded()
        }

    @Test
    fun aReadCancelledAfterItAnsweredStillHasItsBytesAndALateTakebackNeverReachesTheNextRead() =
        VirtualPair.with(options) { pair ->
            val client = pair.client.connection
            val stream = client.openStream()
            write(pair, client.newWriteOp(stream.streamId), stream).also {
                it.settled()
                it.finished()
            }
            val server = serverSideOf(pair)
            val reads = StreamReads()
            val context = currentCoroutineContext()

            server.write(1)
            val first = client.reading(stream.streamId, 1.hours, reads, context)
            pair.runUntil { !first.hand.isOpen() }
            val firstTurn = first.turn()
            // The cancellation reaches the connection after the answer landed and before the caller took it.
            first.cancelled(firstTurn)
            pair.runFor(pair.oneWay)
            val data = assertIs<ReadAnswer.Data>(first.taken(), "an answered read keeps its bytes against a cancellation that came later")
            data.buffer.freeIfNeeded()

            // The same work runs the next read, which finds nothing and waits; the takeback of the first reaches it there.
            val second = client.reading(stream.streamId, 1.hours, reads, context)
            assertSame(first, second, "the stream's one read op runs its next read")
            pair.runFor(pair.oneWay * 2)
            assertTrue(second.hand.isOpen(), "the second read waits for bytes")
            second.cancelled(firstTurn)
            pair.runFor(pair.oneWay * 2)
            assertTrue(second.hand.isOpen(), "a takeback of the read before leaves this one waiting")

            server.write(1)
            pair.runUntil { !second.hand.isOpen() }
            val later = assertIs<ReadAnswer.Data>(second.taken(), "the second read got its own bytes")
            later.buffer.freeIfNeeded()
        }

    /** A write of one byte handed to the connection and run until it answered; its caller has not taken the answer. */
    private suspend fun write(
        pair: VirtualPair,
        fresh: WriteOp,
        stream: QuicByteStream,
    ): WriteOp {
        val buffer = oneByte()
        val op = pair.client.connection.submittedBytes(fresh, stream.streamId, buffer, addressOf(buffer), WriteEnd.More, 1.hours)
        pair.runUntil { !op.hand.isOpen() }
        return op
    }

    private fun oneByte(): PlatformBuffer =
        BufferFactory.Default.allocate(1).apply {
            writeByte(1)
            resetForRead()
        }

    private fun addressOf(buffer: PlatformBuffer): Long = assertIs<ReadAddress.At>(NativeBytes.addressOf(buffer)).address

    /** The stream the client wrote, as the server accepted it. */
    private class Served(
        val stream: QuicByteStream,
        private val scope: CoroutineScope,
        private val pair: VirtualPair,
    ) {
        suspend fun write(count: Int) {
            var done = false
            scope.launch {
                repeat(count) {
                    stream.writeFully(
                        BufferFactory.Default.allocate(1).apply {
                            writeByte(2)
                            resetForRead()
                        },
                        1.hours,
                    )
                }
                done = true
            }
            pair.runUntil { done }
        }
    }

    private suspend fun CoroutineScope.serverSideOf(pair: VirtualPair): Served {
        val server = pair.accept()
        var accepted: QuicByteStream? = null
        launch { accepted = server.acceptStream() }
        pair.runUntil { accepted != null }
        return Served(checkNotNull(accepted), this, pair)
    }
}
