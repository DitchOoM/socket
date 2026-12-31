@file:OptIn(com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.http.Status
import com.ditchoom.http.h3.OwnedStream
import com.ditchoom.http.h3.server.Http3ServerResponse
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
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A body goes to QUIC as DATA frames of at most 16 KiB, encoded from the caller's memory with no staging copy. */
class Http3BodySendTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    @Test
    fun aLargeBodyGoesAsDataFramesOfAtMost16KiB() =
        recordedTest {
            val wire = WireRecorder()
            val response = response(wire, FixtureBuffers)
            val body = bodyOf(BODY)
            response.sendHeaders(Status(200))
            response.writeBody(body, Duration.INFINITE)

            val data = wire.frames().drop(1)
            assertEquals(listOf(16_384, 16_384, BODY - 32_768), data.map { it.payload.size }, "DATA frame sizes")
            assertEquals(List(BODY) { (it % 251).toByte() }, data.flatMap { it.payload }, "the body's bytes, in order")
            assertEquals(BODY, body.position(), "the caller's body is moved past what was sent")
            assertEquals(BODY, body.limit(), "its limit is where it was")
            assertEquals(false, wire.finished, "a streamed body leaves the stream open")
        }

    @Test
    fun aBufferedBodyEndsTheStreamWithItsLastPiece() =
        recordedTest {
            val wire = WireRecorder()
            val response = response(wire, FixtureBuffers)
            response.send(Status(200), Fields.Empty, bodyOf(BODY))

            assertEquals(listOf(16_384, 16_384, BODY - 32_768), wire.frames().drop(1).map { it.payload.size })
            assertEquals(true, wire.finished, "the FIN leaves with the last DATA frame")
            assertEquals(0, wire.finsAlone, "no FIN of its own")
        }

    /** Body-copy gate: HTTP/3 stages none of a body in memory of its own; QUIC's send queue holds its one copy. */
    @Test
    fun aBodyIsEncodedFromTheCallersMemoryWithNoStagingBuffer() =
        recordedTest {
            val counting = CountingFactory()
            val response = response(WireRecorder(), counting)
            response.sendHeaders(Status(200))
            val before = counting.allocatedBytes
            response.writeBody(bodyOf(BODY), Duration.INFINITE)
            assertEquals(0L, counting.allocatedBytes - before, "bytes HTTP/3 drew from its pool to send a $BODY-byte body")
        }

    private class Frame(
        val type: Long,
        val payload: List<Byte>,
    )

    /** Records the endpoint's bytes and how its FIN was sent. */
    private class WireRecorder :
        OwnedStream,
        PeerSees {
        val bytes = mutableListOf<Byte>()
        var finished = false
        var finsAlone = 0
        override val isOpen: Boolean = true
        override val readPolicy: Deadline = Deadline.Within(15.seconds)
        override val writePolicy: Deadline = Deadline.Within(15.seconds)

        override suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure> = Outcome.failed(End.PeerFinished)

        override suspend fun writeAvailable(
            buffer: ReadBuffer,
            deadline: Duration,
        ): WriteResult {
            val n = buffer.remaining()
            written(buffer, fin = false)
            return WriteResult.Wrote.of(n, 0)
        }

        override fun written(
            bytes: ReadBuffer,
            fin: Boolean,
        ) {
            while (bytes.remaining() > 0) this.bytes += bytes.readByte()
            if (fin) finished = true
        }

        override fun finished() {
            finished = true
            finsAlone++
        }

        override suspend fun close() = Unit

        fun frames(): List<Frame> {
            val frames = mutableListOf<Frame>()
            var at = 0

            fun varint(): Long {
                val first = bytes[at++].toInt() and 0xFF
                var value = (first and 0x3F).toLong()
                repeat((1 shl (first ushr 6)) - 1) { value = (value shl 8) or (bytes[at++].toLong() and 0xFF) }
                return value
            }
            while (at < bytes.size) {
                val type = varint()
                val length = varint().toInt()
                frames += Frame(type, bytes.subList(at, at + length).toList())
                at += length
            }
            return frames
        }
    }

    /** [FixtureBuffers], counting the bytes it was asked for. */
    private class CountingFactory : BufferFactory {
        var allocatedBytes = 0L

        override val allocatesNativeMemory: Boolean get() = FixtureBuffers.allocatesNativeMemory

        override fun allocate(
            size: ByteCount,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            allocatedBytes += size.toIntClamped()
            return FixtureBuffers.allocate(size, byteOrder)
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = FixtureBuffers.wrap(array, byteOrder)
    }

    private fun response(
        wire: WireRecorder,
        memory: BufferFactory,
    ): Http3ServerResponse =
        Http3ServerResponse(
            // Keeps nothing, so every buffer HTTP/3 takes from it is a fresh allocation the factory counts.
            H3Stream.both(
                FakeStream(0, wire),
                BufferPool(maxPoolSize = 0, defaultBufferSize = 1.bytes, factory = memory),
                TransportConfig.Default.leaked(),
            ),
        ) { head, fields ->
            val size = QpackFieldSectionCodec.wireSizeOf(head, fields)
            SectionToSend(
                FixtureBuffers.allocate(size.bytes).also {
                    QpackFieldSectionCodec.encodeWith(it, head, fields)
                    it.resetForRead()
                },
            )
        }

    private fun bodyOf(size: Int): PlatformBuffer {
        val body = FixtureBuffers.allocate(size.bytes)
        repeat(size) { body.writeByte((it % 251).toByte()) }
        body.resetForRead()
        return body
    }

    private companion object {
        const val BODY = 40_000
    }
}
