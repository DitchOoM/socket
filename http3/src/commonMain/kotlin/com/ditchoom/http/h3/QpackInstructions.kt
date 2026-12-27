package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.outcome.Value

/**
 * An instruction an encoder sends to the peer's decoder on the QPACK **encoder stream** (RFC 9204
 * §4.3): it mutates the decoder's dynamic table. [QpackEncoderInstructionCodec] is the byte format.
 */
@ExperimentalHttpApi
@InternalHttpApi
public sealed interface QpackEncoderInstruction {
    /** Set Dynamic Table Capacity (§4.3.1): `001` + 5-bit capacity. */
    @Value
    public class SetCapacity(
        public val capacity: Long,
    ) : QpackEncoderInstruction

    /** Insert with Name Reference (§4.3.2): `1` + T (static) + 6-bit name index, then the value literal. */
    @Value
    public class InsertWithNameRef(
        public val nameIndex: Long,
        public val isStatic: Boolean,
        public val value: String,
    ) : QpackEncoderInstruction

    /** Insert with Literal Name (§4.3.3): `01` + H + 5-bit name length, then name + value literals. */
    @Value
    public class InsertWithLiteralName(
        public val name: String,
        public val value: String,
    ) : QpackEncoderInstruction

    /** Duplicate (§4.3.4): `000` + 5-bit relative index of an existing entry. */
    @Value
    public class Duplicate(
        public val index: Long,
    ) : QpackEncoderInstruction
}

/**
 * An instruction a decoder sends back to the peer's encoder on the QPACK **decoder stream** (RFC 9204
 * §4.4): it tells the encoder which entries are safely referenceable / no longer needed.
 */
@ExperimentalHttpApi
@InternalHttpApi
public sealed interface QpackDecoderInstruction {
    /** Section Acknowledgment (§4.4.1): `1` + 7-bit stream id — a field section on that stream decoded. */
    @Value
    public class SectionAck(
        public val streamId: Http3StreamId,
    ) : QpackDecoderInstruction

    /** Stream Cancellation (§4.4.2): `01` + 6-bit stream id — the stream was reset/abandoned. */
    @Value
    public class StreamCancellation(
        public val streamId: Http3StreamId,
    ) : QpackDecoderInstruction

    /**
     * Insert Count Increment (§4.4.3): `00` + 6-bit increment — entries inserted since the last ack.
     *
     * [InsertCountDelta], not a bare `Long`: this is the one relative quantity in QPACK's counting,
     * and the type keeps a flat `1` from being emitted where the difference of two absolute counts belongs.
     */
    @Value
    public class InsertCountIncrement(
        public val increment: InsertCountDelta,
    ) : QpackDecoderInstruction
}

/** Byte format for [QpackEncoderInstruction] (RFC 9204 §4.3). */
@ExperimentalHttpApi
@InternalHttpApi
public object QpackEncoderInstructionCodec {
    private const val INSERT_NAME_REF = 0x80 // 1.......
    private const val INSERT_NAME_REF_STATIC = 0x40 // 1 T (T=1 static)
    private const val INSERT_LITERAL_NAME = 0x40 // 01......
    private const val SET_CAPACITY = 0x20 // 001.....
    // Duplicate is 000..... (no flag bits set above the 5-bit prefix).

    public fun encode(
        buffer: WriteBuffer,
        instruction: QpackEncoderInstruction,
    ) {
        when (instruction) {
            is QpackEncoderInstruction.SetCapacity ->
                QpackPrefixedInteger.encode(buffer, instruction.capacity, prefixBits = 5, firstByteFlags = SET_CAPACITY)
            is QpackEncoderInstruction.InsertWithNameRef -> {
                val flags = INSERT_NAME_REF or (if (instruction.isStatic) INSERT_NAME_REF_STATIC else 0)
                QpackPrefixedInteger.encode(buffer, instruction.nameIndex, prefixBits = 6, firstByteFlags = flags)
                QpackStringLiteral.write(buffer, instruction.value, prefixBits = 7)
            }
            is QpackEncoderInstruction.InsertWithLiteralName -> {
                QpackStringLiteral.write(buffer, instruction.name, prefixBits = 5, flags = INSERT_LITERAL_NAME)
                QpackStringLiteral.write(buffer, instruction.value, prefixBits = 7)
            }
            is QpackEncoderInstruction.Duplicate ->
                QpackPrefixedInteger.encode(buffer, instruction.index, prefixBits = 5)
        }
    }

    /** Total byte length of the instruction at [baseOffset], or [FrameSize.NeedsMoreData] (§4.3 framing). */
    public fun peekLength(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize = peekLength(stream, baseOffset, Int.MAX_VALUE)

    /**
     * [peekLength], with an instruction over [maxBytes] thrown as [Http3Violation.Abuse.FrameOverReadBound] as soon as its
     * head says so: its declared size, or the least it can be when its value literal is not yet in sight.
     */
    public fun peekLength(
        stream: StreamProcessor,
        baseOffset: Int,
        maxBytes: Int,
    ): FrameSize {
        if (stream.available() < baseOffset + 1) return FrameSize.NeedsMoreData
        val first = stream.peekByte(baseOffset).toInt() and 0xFF
        return when {
            first and INSERT_NAME_REF != 0 -> {
                val name = QpackPrefixedInteger.peek(stream, baseOffset, prefixBits = 6) ?: return FrameSize.NeedsMoreData
                val value =
                    QpackStringLiteral.peekLength(stream, baseOffset + name.byteLength, prefixBits = 7)
                        ?: return FrameSize.NeedsMoreData
                within(name.byteLength + value, maxBytes)
            }
            first and INSERT_LITERAL_NAME != 0 -> {
                val name = QpackStringLiteral.peekLength(stream, baseOffset, prefixBits = 5) ?: return FrameSize.NeedsMoreData
                // The value literal takes a byte at least.
                within(name + 1, maxBytes)
                val value =
                    QpackStringLiteral.peekLength(stream, baseOffset + name.toInt(), prefixBits = 7)
                        ?: return FrameSize.NeedsMoreData
                within(name + value, maxBytes)
            }
            else -> {
                // Set Capacity (001) and Duplicate (000) are both a single 5-bit-prefix integer.
                val p = QpackPrefixedInteger.peek(stream, baseOffset, prefixBits = 5) ?: return FrameSize.NeedsMoreData
                FrameSize.declared(p.byteLength, 0L)
            }
        }
    }

    private fun within(
        bytes: Long,
        maxBytes: Int,
    ): FrameSize =
        if (bytes > maxBytes) {
            throw Http3StreamException(Http3Violation.Abuse.FrameOverReadBound(bytes.bytes, maxBytes.bytes))
        } else {
            FrameSize.declared(bytes.toInt(), 0L)
        }

    public fun decode(
        buffer: ReadBuffer,
        scratchPool: BufferPool?,
    ): QpackEncoderInstruction {
        val first = buffer.readByte().toInt() and 0xFF
        return when {
            first and INSERT_NAME_REF != 0 -> {
                val isStatic = first and INSERT_NAME_REF_STATIC != 0
                val nameIndex = QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 6)
                QpackEncoderInstruction.InsertWithNameRef(
                    nameIndex,
                    isStatic,
                    QpackStringLiteral.read(buffer, prefixBits = 7, "QpackEncoderInstruction.value", scratchPool),
                )
            }
            first and INSERT_LITERAL_NAME != 0 -> {
                val name = QpackStringLiteral.readFromFirstByte(buffer, first, prefixBits = 5, "QpackEncoderInstruction.name", scratchPool)
                val value = QpackStringLiteral.read(buffer, prefixBits = 7, "QpackEncoderInstruction.value", scratchPool)
                QpackEncoderInstruction.InsertWithLiteralName(name, value)
            }
            first and SET_CAPACITY != 0 ->
                QpackEncoderInstruction.SetCapacity(QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 5))
            else ->
                QpackEncoderInstruction.Duplicate(QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 5))
        }
    }
}

/** Byte format for [QpackDecoderInstruction] (RFC 9204 §4.4). */
@ExperimentalHttpApi
@InternalHttpApi
public object QpackDecoderInstructionCodec {
    private const val SECTION_ACK = 0x80 // 1.......
    private const val STREAM_CANCELLATION = 0x40 // 01......
    // Insert Count Increment is 00...... (no flag bits set above the 6-bit prefix).

    public fun encode(
        buffer: WriteBuffer,
        instruction: QpackDecoderInstruction,
    ) {
        when (instruction) {
            is QpackDecoderInstruction.SectionAck ->
                QpackPrefixedInteger.encode(buffer, instruction.streamId.id, prefixBits = 7, firstByteFlags = SECTION_ACK)
            is QpackDecoderInstruction.StreamCancellation ->
                QpackPrefixedInteger.encode(buffer, instruction.streamId.id, prefixBits = 6, firstByteFlags = STREAM_CANCELLATION)
            is QpackDecoderInstruction.InsertCountIncrement ->
                QpackPrefixedInteger.encode(buffer, instruction.increment.value, prefixBits = 6)
        }
    }

    /** Total byte length of the instruction at [baseOffset], or [FrameSize.NeedsMoreData] (§4.4 framing). */
    public fun peekLength(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize {
        if (stream.available() < baseOffset + 1) return FrameSize.NeedsMoreData
        val first = stream.peekByte(baseOffset).toInt() and 0xFF
        val prefixBits = if (first and SECTION_ACK != 0) 7 else 6 // 1xxxxxxx vs 01xxxxxx / 00xxxxxx
        val p = QpackPrefixedInteger.peek(stream, baseOffset, prefixBits) ?: return FrameSize.NeedsMoreData
        return FrameSize.declared(p.byteLength, 0L)
    }

    public fun decode(buffer: ReadBuffer): QpackDecoderInstruction {
        val first = buffer.readByte().toInt() and 0xFF
        return when {
            first and SECTION_ACK != 0 ->
                QpackDecoderInstruction.SectionAck(Http3StreamId(QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 7)))
            first and STREAM_CANCELLATION != 0 ->
                QpackDecoderInstruction.StreamCancellation(
                    Http3StreamId(QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 6)),
                )
            else ->
                // The wire-decode boundary: QpackPrefixedInteger rejects overflow with a typed
                // DecodeException and yields non-negative values, so the delta's `require` here can
                // only fire on a local bug, never on peer input.
                QpackDecoderInstruction.InsertCountIncrement(
                    InsertCountDelta(QpackPrefixedInteger.decodeFromFirstByte(buffer, first, prefixBits = 6)),
                )
        }
    }
}

/** A QPACK encoder-stream instruction (RFC 9204 §4.3) written where the QUIC stream encodes it, its exact size first. */
@ExperimentalHttpApi
@InternalHttpApi
public object QpackEncoderInstructionEncoder : Encoder<QpackEncoderInstruction> {
    override fun encode(
        buffer: WriteBuffer,
        value: QpackEncoderInstruction,
        context: EncodeContext,
    ): Unit = QpackEncoderInstructionCodec.encode(buffer, value)

    override fun wireSize(
        value: QpackEncoderInstruction,
        context: EncodeContext,
    ): WireSize =
        WireSize.exact(
            (
                when (value) {
                    is QpackEncoderInstruction.SetCapacity -> QpackPrefixedInteger.encodedLength(value.capacity, prefixBits = 5)
                    is QpackEncoderInstruction.InsertWithNameRef ->
                        QpackPrefixedInteger.encodedLength(value.nameIndex, prefixBits = 6) +
                            QpackStringLiteral.size(value.value, prefixBits = 7)
                    is QpackEncoderInstruction.InsertWithLiteralName ->
                        QpackStringLiteral.size(value.name, prefixBits = 5) + QpackStringLiteral.size(value.value, prefixBits = 7)
                    is QpackEncoderInstruction.Duplicate -> QpackPrefixedInteger.encodedLength(value.index, prefixBits = 5)
                }
            ).bytes,
        )
}

/** A QPACK decoder-stream instruction (RFC 9204 §4.4) written where the QUIC stream encodes it, its exact size first. */
@ExperimentalHttpApi
@InternalHttpApi
public object QpackDecoderInstructionEncoder : Encoder<QpackDecoderInstruction> {
    override fun encode(
        buffer: WriteBuffer,
        value: QpackDecoderInstruction,
        context: EncodeContext,
    ): Unit = QpackDecoderInstructionCodec.encode(buffer, value)

    override fun wireSize(
        value: QpackDecoderInstruction,
        context: EncodeContext,
    ): WireSize =
        WireSize.exact(
            (
                when (value) {
                    is QpackDecoderInstruction.SectionAck -> QpackPrefixedInteger.encodedLength(value.streamId.id, prefixBits = 7)
                    is QpackDecoderInstruction.StreamCancellation -> QpackPrefixedInteger.encodedLength(value.streamId.id, prefixBits = 6)
                    is QpackDecoderInstruction.InsertCountIncrement ->
                        QpackPrefixedInteger.encodedLength(value.increment.value, prefixBits = 6)
                }
            ).bytes,
        )
}
