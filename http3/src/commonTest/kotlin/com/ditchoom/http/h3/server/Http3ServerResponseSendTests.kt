@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3.server

import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.http.Responded
import com.ditchoom.http.Status
import com.ditchoom.http.h3.FakeStream
import com.ditchoom.http.h3.H3Stream
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.http.h3.PeerSees
import com.ditchoom.http.h3.QpackFieldSectionCodec
import com.ditchoom.http.h3.SectionToSend
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.Fields
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.testshared.FixtureBuffers
import com.ditchoom.transport.TransportConfig
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** How many sending calls a buffered response costs its stream, and which of them carries the FIN. */
class Http3ServerResponseSendTests {
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private sealed interface Sent {
        data class Bytes(
            val count: Int,
        ) : Sent

        data class BytesAndFin(
            val count: Int,
        ) : Sent

        data object Fin : Sent
    }

    private class RecordingStream :
        OwnedStream,
        PeerSees {
        val sends = mutableListOf<Sent>()
        override val isOpen: Boolean = true
        override val readPolicy: Deadline = Deadline.Within(15.seconds)
        override val writePolicy: Deadline = Deadline.Within(15.seconds)

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> = Outcome.failed(End.PeerFinished)

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult {
            val n = buffer.remaining()
            buffer.position(buffer.position() + n)
            sends += Sent.Bytes(n)
            return WriteResult.Wrote.of(n, 0)
        }

        override fun written(
            bytes: ReadBuffer,
            fin: Boolean,
        ) {
            val n = bytes.remaining()
            bytes.position(bytes.position() + n)
            sends += if (fin) Sent.BytesAndFin(n) else Sent.Bytes(n)
        }

        override fun finished() {
            sends += Sent.Fin
        }

        override suspend fun close() = Unit
    }

    private fun response(stream: RecordingStream): Http3ServerResponse =
        Http3ServerResponse(
            H3Stream.both(FakeStream(0, stream), FixtureBuffers, TransportConfig.Default.leaked()),
        ) { head, fields ->
            val size = QpackFieldSectionCodec.wireSizeOf(head, fields)
            SectionToSend(
                FixtureBuffers.allocate(size.bytes).also {
                    QpackFieldSectionCodec.encodeWith(it, head, fields)
                    it.resetForRead()
                },
            )
        }

    @Test
    fun aResponseWithoutABodyIsOneWriteThatAlsoEndsTheStream() =
        recordedTest {
            val stream = RecordingStream()
            val response = response(stream)

            response.send(Status(204))
            response.close()

            assertEquals(1, stream.sends.size, "sending calls for a response without a body: ${stream.sends}")
            assertIs<Sent.BytesAndFin>(stream.sends.single())
        }

    @Test
    fun aResponseWithABodyEndsTheStreamWithItsDataFrame() =
        recordedTest {
            val stream = RecordingStream()
            val response = response(stream)
            val body = FixtureBuffers.allocate(5.bytes)
            repeat(5) { body.writeByte(7) }
            body.resetForRead()

            response.send(Status(200), Fields.Empty, body)
            response.close()

            assertEquals(2, stream.sends.size, "sending calls for a response with a body: ${stream.sends}")
            assertIs<Sent.Bytes>(stream.sends[0])
            // The DATA frame: type, length, then the five body bytes.
            assertEquals(Sent.BytesAndFin(2 + 5), stream.sends[1])
        }

    @Test
    fun aStreamedResponseStillEndsWithAFinOfItsOwn() =
        recordedTest {
            val stream = RecordingStream()
            val response = response(stream)

            response.sendHeaders(Status(200))
            response.finish()

            assertEquals(listOf(Sent.Bytes::class, Sent.Fin::class), stream.sends.map { it::class })
        }

    @Test
    fun aSecondAnswerWritesNothingAndIsTheFirstOneHeld() =
        recordedTest {
            val stream = RecordingStream()
            val response = response(stream)

            val first = response.send(Status(204))
            val sentAfterFirst = stream.sends.toList()
            val again = response.send(Status(500))
            val finished = response.finish()
            val reset = response.reset(0x10b)

            assertIs<Responded.Sent>(first)
            for (second in listOf(again, finished, reset)) {
                assertIs<Responded.AlreadyAnswered>(second)
                assertEquals(first, second.first, "the answer held is the first")
            }
            assertEquals(sentAfterFirst, stream.sends, "a second answer must write nothing")
        }

    @Test
    fun aResetAfterTheResponseIsFinishedIsNotAnotherReset() =
        recordedTest {
            val stream = RecordingStream()
            val response = response(stream)

            response.sendHeaders(Status(200))
            val first = response.finish()
            val reset = response.reset(0x10b)

            assertIs<Responded.Sent>(first)
            assertEquals(Responded.AlreadyAnswered(first), reset)
        }
}
