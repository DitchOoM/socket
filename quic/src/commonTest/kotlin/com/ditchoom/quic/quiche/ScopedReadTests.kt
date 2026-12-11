package com.ditchoom.quic.quiche

import com.ditchoom.buffer.writeBytes
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.quic.NextFrame
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.StreamOpen
import com.ditchoom.quic.fold
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.readEach
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.Deadline
import com.ditchoom.transport.LocalStall
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

class ScopedReadTests {
    @Test
    fun aValueIsTakenWithoutAWhen() {
        assertEquals(7, ScopedRead.data(7).getOrElse { 0 })
        assertEquals("Data(7)", ScopedRead.data(7).toString())
    }

    @Test
    fun everyReasonForNoDataReachesTheCallerAsItself() {
        val reasons =
            listOf(
                ScopedRead.End.PeerFinished,
                ScopedRead.End.PeerReset(QuicAppErrorCode(0x10cL)),
                ScopedRead.End.ConnectionEnded(QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported)),
                ScopedRead.DeadlinePassed,
                ScopedRead.Broken(QuicFrameFailure.Unframed),
            )
        for (reason in reasons) {
            val read: ScopedRead<Int> = ScopedRead.noData(reason)
            assertSame(reason, read.fold({ ScopedRead.DeadlinePassed }, { it }))
            assertEquals(-1, read.getOrElse { -1 })
            when (reason) {
                is ScopedRead.End.PeerFinished, is ScopedRead.End.PeerReset, is ScopedRead.End.ConnectionEnded ->
                    assertIs<ScopedRead.End>(reason)
                is ScopedRead.DeadlinePassed, is ScopedRead.Broken -> Unit
            }
        }
    }

    @Test
    fun aBlockThatReturnsAReasonAsItsValueIsStillData() {
        val read: ScopedRead<ScopedRead.NoData> = ScopedRead.data(ScopedRead.End.PeerFinished)
        assertEquals("data", read.fold({ "data" }, { "no data" }))
        assertSame(ScopedRead.End.PeerFinished, read.getOrElse { ScopedRead.DeadlinePassed })
    }

    @Test
    fun anOpenGivesItsStreamOrWhyThereIsNone() {
        assertEquals(7, StreamOpen.opened(7).getOrElse { 0 })
        val ended = StreamOpen.NotOpened.ConnectionEnded(QuicConnectionEnd.TimedOut.Idle(LocalStall.Unsupported))
        for (reason in listOf(ended, StreamOpen.NotOpened.DeadlinePassed)) {
            val open: StreamOpen<Int> = StreamOpen.notOpened(reason)
            assertSame(reason, open.fold({ ended }, { it }))
            assertEquals(-1, open.getOrElse { -1 })
        }
        val kept: StreamOpen<StreamOpen.NotOpened> = StreamOpen.opened(StreamOpen.NotOpened.DeadlinePassed)
        assertEquals("opened", kept.fold({ "opened" }, { "not opened" }))
    }

    @Test
    fun readEachRunsItsBlockOnEveryChunkAndReturnsWhyTheStreamStopped() =
        recordedTest {
            val stream = ScriptedReceive(chunks = 3, then = ScopedRead.End.PeerReset(QuicAppErrorCode(9L)))
            var seen = 0
            val why = stream.readEach { seen += it.remaining() }
            assertEquals(3 * CHUNK, seen)
            assertEquals(QuicAppErrorCode(9L), assertIs<ScopedRead.End.PeerReset>(why).code)
        }

    /** A receive stream that gives [chunks] chunks, then [then]. */
    private class ScriptedReceive(
        private var chunks: Int,
        private val then: ScopedRead.NoData,
    ) : QuicReadSeam {
        override val id = QuicStreamId(3)
        override val readPolicy: Deadline = Deadline.UntilClosed

        override suspend fun readNext(policy: Deadline): Any {
            if (chunks == 0) return then
            chunks--
            val buffer = BufferFactory.Default.allocate(CHUNK.bytes)
            buffer.writeBytes(ByteArray(CHUNK))
            buffer.resetForRead()
            return buffer
        }

        override fun readDone(bytes: ReadBuffer) = bytes.freeIfNeeded()

        override suspend fun readNextKeeping(
            policy: Deadline,
            atLeast: ReadAtLeast,
        ): Any = readNext(policy)

        override fun readKept(bytes: ReadBuffer) = readDone(bytes)

        override suspend fun <T> receiveNext(
            decoder: Decoder<T>,
            framing: FrameDetector,
            maxFrameBytes: ByteCount,
            policy: Deadline,
        ): NextFrame<T> = throw UnsupportedOperationException()

        override fun receiveDone() = Unit

        override fun stop(code: QuicAppErrorCode) = Unit
    }

    private companion object {
        const val CHUNK = 16
    }
}
