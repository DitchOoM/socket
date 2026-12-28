package com.ditchoom.http.h3

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.Bytes
import com.ditchoom.quic.NotNow
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.SendEnd
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/** The seam's stream keeps QUIC's own stream exceptions behind HTTP/3's transport failures. */
class H3StreamTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun aReadAfterThisSideStoppedReadingIsATypedTransportFailure() =
        recordedTest {
            val stream =
                H3Stream.both(
                    FakeStream(0, StalledStream(prefix = listOf(1, 2))),
                    FixtureBuffers,
                    TransportConfig.Default.leaked(),
                )
            stream.reset(Http3ErrorCode.REQUEST_CANCELLED)
            val failure =
                assertFailsWith<Http3TransportException> {
                    stream.reading {
                        stream.readNextKeeping(
                            ReadAtLeast.Any,
                            stream.begins(5.seconds),
                        )
                    }
                }
            assertEquals(0L, assertIs<Http3TransportFailure.Gone.ReadingStopped>(failure.failure).streamId.id)
        }

    @Test
    fun aWriteQuicRefusesForAnotherSenderIsATypedTransportFailure() =
        recordedTest {
            val quic = FakeStream(4, StalledStream(prefix = listOf(1, 2)))
            quic.send.refuseWith = NotNow.SenderBusy
            val stream = H3Stream.both(quic, FixtureBuffers, TransportConfig.Default.leaked())
            val bytes = FixtureBuffers.allocate(3.bytes).also { it.resetForRead() }
            val failure = assertFailsWith<Http3TransportException> { stream.send(bytes, Bytes, SendEnd.More, stream.writePolicy) }
            assertEquals(4L, assertIs<Http3TransportFailure.NotNow.SenderBusy>(failure.failure).streamId.id)
        }

    @Test
    fun aFinishRefusedForAnotherSenderIsLoudAndLeavesTheDirectionOpen() =
        recordedTest {
            val quic = FakeStream(4, StalledStream(prefix = listOf(1, 2)))
            quic.send.finishRefusal = NotNow.SenderBusy
            val stream = H3Stream.both(quic, FixtureBuffers, TransportConfig.Default.leaked())
            val failure = assertFailsWith<Http3TransportException> { stream.finish() }
            assertIs<Http3TransportFailure.NotNow.SenderBusy>(failure.failure)
            quic.send.finishRefusal = null
            stream.finish()
            assertEquals(2, quic.send.finishes, "the refused FIN is asked again, as the direction stayed open")
        }
}
