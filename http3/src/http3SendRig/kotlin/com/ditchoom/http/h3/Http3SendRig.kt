package com.ditchoom.http.h3

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.http.h3.server.Http3ServerResponse
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicSendStream
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.RangeWriter
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamSend
import com.ditchoom.quic.StreamWrite
import com.ditchoom.transport.TransportConfig
import kotlin.time.Duration.Companion.seconds

// HTTP/3's send of a body chunk with no transport under it, which every platform's allocation gate counts (the JVM's
// Http3WriteAllocationTest, and the Kotlin/Native and ART gates of src/allocationGateTest).

/** What the stream encodes through: its memory itself, or a writer over it with no address, as the core's is. */
internal enum class Through { Addressed, NoAddress }

/** A response whose body goes to [send]. */
internal fun responseOver(send: QuicSendStream): Http3ServerResponse {
    val pool = BufferPool(threadingMode = ThreadingMode.MultiThreaded, factory = BufferFactory.Default)
    return Http3ServerResponse(H3Stream.sendOnly(send, pool, TransportConfig.Default)) {
        BufferFactory.Default.allocate(0).also { it.resetForRead() }
    }
}

/** [size] bytes counting up, ready to read. */
internal fun bodyChunkOf(size: Int): PlatformBuffer =
    BufferFactory.Default.allocate(size).apply {
        repeat(size) { writeByte(it.toByte()) }
        resetForRead()
    }

/** A stream that encodes or copies every send into the one buffer, as the core's open chunk takes a value that fits. */
internal class InPlaceSend(
    through: Through,
) : SeamSendStream() {
    private val chunk: PlatformBuffer = BufferFactory.Default.allocate(64 * 1024)
    private val writer: WriteBuffer =
        when (through) {
            Through.Addressed -> chunk
            Through.NoAddress -> NoAddressWriter(chunk)
        }
    var taken = 0L
        private set
    override val id = QuicStreamId(0)
    override val writePolicy: WritePolicy = WritePolicy.Bounded(15.seconds)

    override suspend fun write(
        bytes: ReadBuffer,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite {
        chunk.resetForWrite()
        taken += bytes.remaining()
        chunk.write(bytes)
        return StreamWrite.Written
    }

    override fun <T> tryWriteValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
    ): StreamSend {
        chunk.resetForWrite()
        encoder.encode(writer, value, EncodeContext.Empty)
        taken += chunk.position()
        return StreamSend.Sent
    }

    override suspend fun <T> writeValue(
        value: T,
        encoder: Encoder<T>,
        end: SendEnd,
        policy: WritePolicy,
    ): StreamWrite {
        tryWriteValue(value, encoder, end)
        return StreamWrite.Written
    }

    override suspend fun writeEnd(): StreamWrite = StreamWrite.Written

    override fun reset(code: QuicAppErrorCode) = Unit

    override fun tryWriteEnd(): StreamSend = throw UnsupportedOperationException("HTTP/3 sends")
}

/** Writes into [into] through no address of its own, and copies a range in place, as the core's value writer does. */
private class NoAddressWriter(
    private val into: PlatformBuffer,
) : RangeWriter {
    override val byteOrder: ByteOrder get() = into.byteOrder

    override fun position(): Int = into.position()

    override fun position(newPosition: Int) = into.position(newPosition)

    override fun limit(): Int = into.limit()

    override fun setLimit(limit: Int) = into.setLimit(limit)

    override fun resetForWrite() {
        into.resetForWrite()
    }

    override fun writeByte(byte: Byte): WriteBuffer = apply { into.writeByte(byte) }

    override fun writeShort(short: Short): WriteBuffer = apply { into.writeShort(short) }

    override fun writeInt(int: Int): WriteBuffer = apply { into.writeInt(int) }

    override fun writeLong(long: Long): WriteBuffer = apply { into.writeLong(long) }

    override fun set(
        index: Int,
        byte: Byte,
    ): WriteBuffer = apply { into[index] = byte }

    override fun writeBytes(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ): WriteBuffer = apply { into.writeBytes(bytes, offset, length) }

    override fun writeString(
        text: CharSequence,
        charset: Charset,
    ): WriteBuffer = apply { into.writeString(text, charset) }

    override fun write(buffer: ReadBuffer) = into.write(buffer)

    override fun writeRange(
        source: ReadBuffer,
        from: Int,
        length: Int,
    ) {
        for (i in 0 until length) into.writeByte(source[from + i])
    }
}
