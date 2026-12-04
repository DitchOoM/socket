package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.http3.codec.Http3ErrorCode
import com.ditchoom.socket.quic.Bytes
import com.ditchoom.socket.quic.ReadAtLeast
import com.ditchoom.socket.quic.StreamWrite
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** The seam's stream keeps QUIC's own stream exceptions behind HTTP/3's transport failures. */
class H3StreamTests {
    @Test
    fun aReadAfterThisSideStoppedReadingIsATypedTransportFailure() =
        recordedTest {
            val stream = H3Stream.both(FakeStream(0, StalledStream(prefix = listOf(1, 2))), BufferFactory.Default, TransportConfig())
            stream.reset(Http3ErrorCode.REQUEST_CANCELLED)
            val failure = assertFailsWith<Http3TransportException> { stream.reading { stream.readNextKeeping(ReadAtLeast.Any, 5.seconds) } }
            assertEquals(0L, assertIs<Http3TransportFailure.ReadingStopped>(failure.failure).streamId.id)
        }

    @Test
    fun aWriteQuicRefusesForAnotherSenderIsATypedTransportFailure() =
        recordedTest {
            val quic = FakeStream(4, StalledStream(prefix = listOf(1, 2)))
            quic.send.refuseWith = StreamWrite.NotWritten.SenderBusy
            val stream = H3Stream.both(quic, BufferFactory.Default, TransportConfig())
            val bytes = BufferFactory.Default.allocate(3).also { it.resetForRead() }
            val failure = assertFailsWith<Http3TransportException> { stream.send(bytes, Bytes) }
            assertEquals(4L, assertIs<Http3TransportFailure.SenderBusy>(failure.failure).streamId.id)
        }

    @Test
    fun aFinishRefusedForAnotherSenderIsLoudAndLeavesTheDirectionOpen() =
        recordedTest {
            val quic = FakeStream(4, StalledStream(prefix = listOf(1, 2)))
            quic.send.finishRefusal = StreamWrite.NotWritten.SenderBusy
            val stream = H3Stream.both(quic, BufferFactory.Default, TransportConfig())
            val failure = assertFailsWith<Http3TransportException> { stream.finish() }
            assertIs<Http3TransportFailure.SenderBusy>(failure.failure)
            quic.send.finishRefusal = null
            stream.finish()
            assertEquals(2, quic.send.finishes, "the refused FIN is asked again, as the direction stayed open")
        }
}
