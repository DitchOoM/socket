package com.ditchoom.socket.http3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.flow.BytesWritten
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.ReadResult
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.http3.codec.QpackFieldSectionCodec
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** A body goes to QUIC as DATA frames of at most 16 KiB, encoded from the caller's memory with no staging copy. */
class Http3BodySendTests {
    @Test
    fun aLargeBodyGoesAsDataFramesOfAtMost16KiB() =
        recordedTest {
            val wire = WireRecorder()
            val response = response(wire, BufferFactory.Default)
            val body = bodyOf(BODY)
            response.sendHeaders(200)
            response.writeBody(body)

            val data = wire.frames().drop(1)
            assertEquals(listOf(16_384, 16_384, BODY - 32_768), data.map { it.payload.size }, "DATA frame sizes")
            assertEquals(List(BODY) { (it % 251).toByte() }, data.flatMap { it.payload }, "the body's bytes, in order")
            assertEquals(0, body.position(), "the caller's body is not moved")
            assertEquals(false, wire.finished, "a streamed body leaves the stream open")
        }

    @Test
    fun aBufferedBodyEndsTheStreamWithItsLastPiece() =
        recordedTest {
            val wire = WireRecorder()
            val response = response(wire, BufferFactory.Default)
            response.send(200, body = bodyOf(BODY))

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
            response.sendHeaders(200)
            val before = counting.allocatedBytes
            response.writeBody(bodyOf(BODY))
            assertEquals(0L, counting.allocatedBytes - before, "bytes HTTP/3 drew from its pool to send a $BODY-byte body")
        }

    private class Frame(
        val type: Long,
        val payload: List<Byte>,
    )

    /** Records the endpoint's bytes and how its FIN was sent. */
    private class WireRecorder :
        ByteStream,
        PeerSees {
        val bytes = mutableListOf<Byte>()
        var finished = false
        var finsAlone = 0
        override val isOpen: Boolean = true
        override val readPolicy: ReadPolicy = ReadPolicy.Bounded(15.seconds)
        override val writePolicy: WritePolicy = WritePolicy.Bounded(15.seconds)

        override suspend fun read(deadline: Duration): ReadResult = ReadResult.End

        override suspend fun write(
            buffer: ReadBuffer,
            deadline: Duration,
        ): BytesWritten {
            val n = buffer.remaining()
            written(buffer, fin = false)
            return BytesWritten(n)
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

    /** [BufferFactory.Default], counting the bytes it was asked for. */
    private class CountingFactory : BufferFactory {
        var allocatedBytes = 0L

        override fun allocate(
            size: Int,
            byteOrder: ByteOrder,
        ): PlatformBuffer {
            allocatedBytes += size
            return BufferFactory.Default.allocate(size, byteOrder)
        }

        override fun wrap(
            array: ByteArray,
            byteOrder: ByteOrder,
        ): PlatformBuffer = BufferFactory.Default.wrap(array, byteOrder)
    }

    private fun response(
        wire: WireRecorder,
        memory: BufferFactory,
    ): Http3ServerResponse =
        Http3ServerResponse(
            H3Stream.both(FakeStream(0, wire), memory, TransportConfig()),
            // Keeps nothing, so every buffer HTTP/3 takes from it is a fresh allocation the factory counts.
            BufferPool(maxPoolSize = 0, defaultBufferSize = 1, factory = memory),
            TransportConfig(),
        ) { fields ->
            val size = (QpackFieldSectionCodec.wireSize(fields, EncodeContext.Empty) as WireSize.Exact).bytes
            BufferFactory.Default.allocate(size).also {
                QpackFieldSectionCodec.encode(it, fields, EncodeContext.Empty)
                it.resetForRead()
            }
        }

    private fun bodyOf(size: Int): PlatformBuffer {
        val body = BufferFactory.Default.allocate(size)
        repeat(size) { body.writeByte((it % 251).toByte()) }
        body.resetForRead()
        return body
    }

    private companion object {
        const val BODY = 40_000
    }
}
