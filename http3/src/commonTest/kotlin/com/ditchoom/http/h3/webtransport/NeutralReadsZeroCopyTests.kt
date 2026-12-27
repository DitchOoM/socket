@file:OptIn(com.ditchoom.io.InternalIoApi::class, com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.http.h3.SeamReceiveStream
import com.ditchoom.http.h3.StillClock
import com.ditchoom.io.Deadline
import com.ditchoom.io.ScopedReads
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import com.ditchoom.outcome.LossCause
import com.ditchoom.quic.NextFrame
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.QuicStreamReceiver
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamReceive
import com.ditchoom.quic.WaitEnd
import com.ditchoom.sansio.Clock
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testkit.virtualClocks
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.webtransport.WebTransportAppErrorCode
import kotlinx.coroutines.delay
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A neutral WebTransport stream's reads copy nothing: what a block is lent is the very buffer the QUIC stream holds, and what the
 * block leaves stays in that buffer for the next read. Proved on a QUIC stream that holds one buffer and gives out no other, so a
 * copy anywhere in the read path would show as a different object.
 */
class NeutralReadsZeroCopyTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun everyReadIsLentTheStreamsOwnBufferAndWhatItLeavesStaysThere() =
        recordedTest {
            val held = FixtureBuffers.allocate(64.bytes).also { buffer -> repeat(64) { buffer.writeByte(it.toByte()) } }
            held.resetForRead()
            val stream = HoldsOneBuffer(held, atEnd = End.PeerFinished.asRead())
            val reads = neutral(stream)
            val seen = ArrayList<Int>()
            repeat(4) {
                val got =
                    reads
                        .read(atLeast = 16) {
                            assertSame(held, unguarded(), "the block was lent a buffer other than the stream's own")
                            repeat(16) { seen += readByte().toInt() }
                        }.fold({ true }, { false })
                assertTrue(got, "read $it ended")
            }
            assertEquals((0 until 64).toList(), seen)
            assertEquals(0, held.remaining(), "the reads took every byte of the stream's buffer")
            assertEquals(4, stream.lent, "each read was lent the buffer")
            val end = reads.read { skip() }.fold({ null }, { it })
            assertSame(End.PeerFinished, end)
        }

    @Test
    fun aStreamThatEndsWithFewerBytesThanAReadAskedForAnswersItsEndThenLendsWhatIsLeft() =
        recordedTest {
            val held = FixtureBuffers.allocate(5.bytes).also { buffer -> repeat(5) { buffer.writeByte(it.toByte()) } }
            held.resetForRead()
            val reads = neutral(HoldsOneBuffer(held, atEnd = End.PeerFinished.asRead()))
            // The peer finished with 5 bytes held: a read that waits for 16 is answered the end, and the 5 stay for a read that asks for fewer.
            assertSame(End.PeerFinished, reads.read(atLeast = 16) { skip() }.fold({ null }, { it }))
            val left = reads.read { List(remaining) { readByte().toInt() } }.fold({ it }, { null })
            assertEquals(listOf(0, 1, 2, 3, 4), left)
        }

    @Test
    fun aFrameThatBrokeItsRuleEndsTheReadsAsALossThatKeepsTheFailureAsItsCause() =
        recordedTest {
            val broke = QuicFrameFailure.Truncated(3.bytes)
            val reads = neutral(HoldsOneBuffer(FixtureBuffers.allocate(1.bytes), atEnd = ScopedRead.Broken(broke)))
            val ended: Any? = reads.read(atLeast = 16) { skip() }.fold({ null }, { it })
            val end = assertIs<End.Lost>(ended)
            val cause: Any = assertIs<LossCause.Failed>(end.cause).failure
            assertSame<Any>(broke, cause)
        }

    /** The stream says the session is gone after 4 seconds, and the session's end never comes: the read's 5 seconds count for both. */
    @Test
    fun aStreamsEndAndItsSessionsEndAreOneWait() =
        recordedTest {
            val clock = testScheduler.virtualClocks().monotonic
            val gone = ScopedRead.End.PeerReset(QuicAppErrorCode(WebTransportWire.WT_SESSION_GONE))
            val reads = neutral(HoldsOneBuffer(FixtureBuffers.allocate(1.bytes).apply { position(1) }, gone, 4.seconds, clock))
            val end = reads.read(Deadline.Within(5.seconds)) { skip() }.fold({ null }, { it })
            assertIs<End.PeerReset>(end)
            assertEquals(5_000, testScheduler.currentTime)
        }

    private fun End.asRead(): ScopedRead.NoData = ScopedRead.End.PeerFinished

    @OptIn(com.ditchoom.transport.InternalSocketApi::class)
    private fun neutral(stream: HoldsOneBuffer): com.ditchoom.webtransport.WebTransportReceiveStream {
        val core = (testSessions().admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
        val adopted = (core.streams.adopt(RawStream.ReceiveOnly(stream)) as StreamAdoption.Adopted).stream
        val reads = NeutralReads(WebTransportReceiveStream(stream, adopted))
        return object : com.ditchoom.webtransport.WebTransportReceiveStream {
            override val readPolicy: Deadline = Deadline.Within(5.seconds)
            override val scopedReads: ScopedReads get() = reads

            override fun stop(code: WebTransportAppErrorCode) = Unit
        }
    }

    /**
     * A QUIC stream holding one buffer, which it lends as it is and never replaces. A read that asks for more bytes than are held is
     * answered the end, the bytes kept (the real stream's answer to a read it cannot meet at its end).
     */
    private class HoldsOneBuffer(
        private val held: ReadBuffer,
        private val atEnd: ScopedRead.NoData,
        private val endsAfter: Duration = Duration.ZERO,
        override val clock: Clock = StillClock,
    ) : SeamReceiveStream() {
        override val id = QuicStreamId(3)
        override val readPolicy: Deadline = Deadline.Within(1.seconds)
        var lent = 0

        override suspend fun readNextKeeping(
            until: WaitEnd,
            atLeast: ReadAtLeast,
        ): Any =
            if (held.hasRemaining() && held.remaining() >= atLeast.bytes.inWholeBytes) {
                lent++
                held
            } else {
                delay(endsAfter)
                if (held.hasRemaining() && atEnd is ScopedRead.End) ScopedRead.EndedShort(atEnd) else atEnd
            }

        override fun readKept(bytes: ReadBuffer) = Unit

        override suspend fun readNext(policy: Deadline): Any = readNextKeeping(WaitEnd.of(policy.toDuration(), clock), ReadAtLeast.Any)

        override fun readDone(bytes: ReadBuffer) = Unit

        override suspend fun <T> receiveNext(
            decoder: Decoder<T>,
            framing: FrameDetector,
            maxFrameBytes: ByteCount,
            until: WaitEnd,
        ): NextFrame<T> = throw UnsupportedOperationException()

        override fun receiveDone() = Unit

        override fun stop(code: QuicAppErrorCode) = Unit

        override fun receive(receiver: QuicStreamReceiver): StreamReceive = StreamReceive.NotReceiving.AlreadyReading
    }
}
