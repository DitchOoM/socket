@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.http.h3.ConnectStreamPeer
import com.ditchoom.http.h3.FakeQuicConnection
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.QuicLink
import com.ditchoom.http.h3.SeamSendStream
import com.ditchoom.io.Deadline
import com.ditchoom.io.write
import com.ditchoom.quic.NeverThis
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A message on a WebTransport stream may be several writes on its QUIC stream: the caller gives its thread up after the last, never between two. */
class WebTransportMessageTurnTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    /** A stream on which a turn is always due, and one value takes [MOST] bytes. */
    private class AlwaysDue : SeamSendStream() {
        val told = ArrayList<String>()
        override val id = QuicStreamId(4)
        override val writePolicy: Deadline = Deadline.UntilClosed

        override fun turnDue(): Boolean = true

        override suspend fun giveTurn() {
            told += "turn"
        }

        override suspend fun write(
            bytes: ReadBuffer,
            end: SendEnd,
            policy: Deadline,
        ): StreamWrite {
            told += "bytes"
            return StreamWrite.Written
        }

        override suspend fun <T> writeValue(
            value: T,
            encoder: Encoder<T>,
            end: SendEnd,
            policy: Deadline,
        ): StreamWrite {
            if (value is ReadBuffer && encoder is SizedHeaderFirst<*> && told.none { it == "too large" }) {
                told += "too large"
                return NeverThis.TooLarge(value.remaining().toLong().bytes, MOST.bytes)
            }
            told += "value"
            return StreamWrite.Written
        }

        override fun <T> tryWriteValue(
            value: T,
            encoder: Encoder<T>,
            end: SendEnd,
        ): StreamSend = throw UnsupportedOperationException()

        override suspend fun writeEnd(): StreamWrite = StreamWrite.Written

        override fun tryWriteEnd(): StreamSend = StreamSend.Queued

        override fun reset(code: QuicAppErrorCode) = Unit
    }

    @Test
    fun theTurnComesAfterTheMessageAndNotBehindItsFirstPiece() =
        recordedTest {
            val quic = AlwaysDue()
            val link = QuicLink(FakeQuicConnection(), TransportConfig.Default)
            val table = WebTransportSessions(WebTransportSessionLimit(8u), link)
            val session = (table.admit(QuicStreamId(0)) as SessionAdmit.Admitted).session
            val live = LiveStream(session, RawStream.SendOnly(FakeStream(4, ConnectStreamPeer()).send))
            val stream = WebTransportSendStream(quic, live, HeaderDue.Owed(WebTransportWire.WT_UNI_STREAM_TYPE, 0))
            val message = FixtureBuffers.allocate((4 * MOST).bytes)
            repeat(4 * MOST) { message.writeByte(1) }
            message.resetForRead()
            assertSame(WebTransportWrite.Written, stream.write(message))
            assertEquals(listOf("too large", "value", "bytes", "turn"), quic.told)
            quic.told.clear()
            // A message in several runs, on the neutral stream: its verb counts for itself, and none of the runs gives a turn.
            val sent = NeutralSendStream(stream) { FixtureBuffers }.write { repeat(4) { writeBytes(ByteArray(RUN) { 1 }, 0, RUN) } }
            assertTrue(sent.fold({ true }, { false }))
            assertTrue(quic.told.size > 1, "the message was one run, so the test measures nothing")
            assertEquals(setOf("bytes"), quic.told.toSet())
        }

    private companion object {
        const val MOST = 64
        const val RUN = 64 * 1024
    }
}
