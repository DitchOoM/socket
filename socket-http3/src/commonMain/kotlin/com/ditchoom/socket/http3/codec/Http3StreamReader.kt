package com.ditchoom.socket.http3.codec

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.flow.ByteStream
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import kotlinx.coroutines.CancellationException
import kotlin.time.Duration

/**
 * Reads a stream of RFC 9114 §7.1 frames where the stream's bytes lie: a frame is parsed in the buffer the stream
 * lends, and the part of a frame not yet arrived is left there for the next read, which waits until the frame is whole.
 *
 * A DATA frame's payload is handed out as it arrives: each [Http3Frame.Data] [nextFrame] returns is a piece of one, so
 * a frame larger than a read is read in parts, none copied. Any other frame is returned whole; one larger than
 * [LendAtLeast.MAX_BYTES] is joined in a buffer of its own.
 *
 * [nextFrame] returns null at the peer's FIN between frames; a FIN within a frame, or a reset, throws
 * [Http3StreamException]. A connection that ends without the peer's FIN throws the transport's close exception once
 * the frames it held are read, never null.
 *
 * The payload of a returned DATA, HEADERS, PUSH_PROMISE or unknown frame is borrowed from the stream: read or copy it
 * before the next call, which (or [release]) ends the borrow. One reader reads one stream at a time.
 */
class Http3StreamReader internal constructor(
    private val source: LendingSource,
) {
    /** Reads [stream]'s frames, joining what arrives in [processor]; bytes it holds carry to the next reader made over it. */
    constructor(stream: ByteStream, processor: StreamProcessor) : this(ProcessorSource(stream, processor, BufferFactory.Default))

    private var held: Held = Held.Wanting.ANY
    private var framing: Framing = Framing.AwaitingHeader
    private var borrowed: Borrowed = Borrowed.Nothing

    /**
     * The next frame, or a piece of a DATA frame, reading from the stream as needed; null once the stream has ended
     * between frames.
     */
    suspend fun nextFrame(timeout: Duration = Duration.INFINITE): Http3Frame? {
        endBorrow()
        while (true) {
            val holding =
                when (val now = held) {
                    is Held.Holding -> now
                    is Held.Wanting -> {
                        held = lendFor(now, timeout)
                        continue
                    }
                    Held.Over -> return endOfFrames()
                    is Held.Truncated -> throw Http3StreamException(Http3Violation.FrameTruncatedAtEnd(now.kept))
                    is Held.Broken -> throw now.failure
                }
            val bytes = holding.bytes
            when (val at = framing) {
                Framing.AwaitingHeader -> {
                    val start = bytes.position()
                    val available = bytes.remaining()
                    if (available == 0) {
                        wantMore(holding, start, LendAtLeast.Any)
                        continue
                    }
                    val typeBytes = VarIntCodec.lengthFromPrefix(bytes[start].toInt())
                    if (available < typeBytes) {
                        wantMore(holding, start, LendAtLeast.moreThan(available))
                        continue
                    }
                    // WT_STREAM has no length: it is refused on its type alone, before a length that is not there.
                    if (bytes.varIntAt(start, typeBytes) == WebTransportWire.WT_BIDI_STREAM_SIGNAL) {
                        throw Http3StreamException(Http3Violation.WebTransportStreamSignalOutOfPlace)
                    }
                    if (available == typeBytes) {
                        wantMore(holding, start, LendAtLeast.moreThan(available))
                        continue
                    }
                    val headerBytes = typeBytes + VarIntCodec.lengthFromPrefix(bytes[start + typeBytes].toInt())
                    if (available < headerBytes) {
                        wantMore(holding, start, LendAtLeast.moreThan(available))
                        continue
                    }
                    val type = bytes.varIntAt(start, typeBytes)
                    val length = bytes.varIntAt(start + typeBytes, headerBytes - typeBytes)
                    if (length > Int.MAX_VALUE) throw lengthOutOfRange(start + typeBytes, length)
                    if (headerBytes + length > Int.MAX_VALUE) {
                        throw Http3StreamException(Http3Violation.FrameSizeExceedsAddressableRange)
                    }
                    if (type == Http3FrameType.DATA) {
                        bytes.position(start + headerBytes)
                        if (length == 0L) return Http3Frame.Data(ReadBuffer.EMPTY_BUFFER)
                        framing = Framing.InData(left = length, seen = headerBytes.toLong())
                        continue
                    }
                    val whole = headerBytes + length.toInt()
                    if (whole > LendAtLeast.MAX_BYTES) {
                        // Memory follows the bytes that arrive, never the length the peer declares.
                        framing = Framing.Assembling(source.allocate(LendAtLeast.MAX_BYTES), whole)
                        continue
                    }
                    if (available < whole) {
                        wantMore(holding, start, LendAtLeast.of(whole))
                        continue
                    }
                    val frame = decoded(bytes.readBytes(whole))
                    if (borrowed === Borrowed.Nothing) handBack(holding)
                    return frame
                }
                is Framing.InData -> {
                    val available = bytes.remaining()
                    if (available == 0) {
                        wantMore(holding, bytes.position(), LendAtLeast.Any)
                        continue
                    }
                    val piece = minOf(at.left, available.toLong()).toInt()
                    val payload = bytes.readBytes(piece)
                    framing = if (piece.toLong() == at.left) Framing.AwaitingHeader else Framing.InData(at.left - piece, at.seen + piece)
                    borrowed = Borrowed.Piece(payload)
                    return Http3Frame.Data(payload)
                }
                is Framing.Assembling -> {
                    val piece = minOf(at.whole - at.into.position(), bytes.remaining())
                    if (piece == 0) {
                        wantMore(holding, bytes.position(), LendAtLeast.Any)
                        continue
                    }
                    val into = grownFor(at.into, piece, at.whole)
                    val limit = bytes.limit()
                    bytes.setLimit(bytes.position() + piece)
                    into.write(bytes)
                    bytes.setLimit(limit)
                    if (into.position() < at.whole) {
                        if (into !== at.into) framing = Framing.Assembling(into, at.whole)
                        continue
                    }
                    into.resetForRead()
                    framing = Framing.AwaitingHeader
                    return decoded(into)
                }
            }
        }
    }

    /**
     * Reads a single QUIC varint (RFC 9000 §16): the stream-type prefix that precedes the frames on a unidirectional
     * stream (RFC 9114 §6.2). Throws [Http3StreamException] if the stream ends before a whole varint or is reset.
     */
    suspend fun nextVarInt(timeout: Duration = Duration.INFINITE): Long {
        endBorrow()
        while (true) {
            val holding =
                when (val now = held) {
                    is Held.Holding -> now
                    is Held.Wanting -> {
                        held = lendFor(now, timeout)
                        continue
                    }
                    Held.Over, is Held.Truncated -> throw Http3StreamException(Http3Violation.VarIntTruncatedAtEnd)
                    is Held.Broken -> throw now.failure
                }
            if (!varIntIsWhole(holding)) continue
            val bytes = holding.bytes
            val start = bytes.position()
            val size = VarIntCodec.lengthFromPrefix(bytes[start].toInt())
            bytes.position(start + size)
            val value = bytes.varIntAt(start, size)
            handBack(holding)
            return value
        }
    }

    /**
     * The value of the next QUIC varint **without consuming it**; null at a clean end of a stream with nothing left.
     * Throws [Http3StreamException] if the stream ends mid-varint or is reset. Demultiplexes a stream's leading varint
     * (e.g. a WebTransport bidirectional-stream signal) before it is read as HTTP/3 frames.
     */
    suspend fun peekVarInt(timeout: Duration = Duration.INFINITE): Long? {
        endBorrow()
        while (true) {
            val holding =
                when (val now = held) {
                    is Held.Holding -> now
                    is Held.Wanting -> {
                        held = lendFor(now, timeout)
                        continue
                    }
                    Held.Over -> return null
                    is Held.Truncated -> throw Http3StreamException(Http3Violation.VarIntTruncatedAtEnd)
                    is Held.Broken -> throw now.failure
                }
            if (!varIntIsWhole(holding)) continue
            val bytes = holding.bytes
            val value = bytes.varIntAt(bytes.position(), VarIntCodec.lengthFromPrefix(bytes[bytes.position()].toInt()))
            handBack(holding)
            return value
        }
    }

    /** Ends the borrow, gives back what the reader holds and lets the stream go. Reads after it find no frames. */
    fun release() {
        endBorrow()
        when (val at = framing) {
            is Framing.Assembling -> at.into.freeIfNeeded()
            Framing.AwaitingHeader, is Framing.InData -> Unit
        }
        framing = Framing.AwaitingHeader
        when (val now = held) {
            is Lend.Bytes -> source.giveBack(now.bytes)
            is Held.Drained -> now.bytes.freeIfNeeded()
            is Held.Wanting, Held.Over, is Held.Truncated, is Held.Broken -> Unit
        }
        held = Held.Over
        source.letGo()
    }

    // Whether the varint at [holding]'s position is whole there; when it is not, the reader asks for more.
    private fun varIntIsWhole(holding: Held.Holding): Boolean {
        val bytes = holding.bytes
        val start = bytes.position()
        val available = bytes.remaining()
        val whole = available > 0 && available >= VarIntCodec.lengthFromPrefix(bytes[start].toInt())
        if (!whole) wantMore(holding, start, LendAtLeast.moreThan(available))
        return whole
    }

    private fun endOfFrames(): Http3Frame? =
        when (val at = framing) {
            Framing.AwaitingHeader -> null
            is Framing.InData -> throw Http3StreamException(Http3Violation.FrameTruncatedAtEnd(at.seen.toTruncatedCount()))
            is Framing.Assembling -> {
                val seen = at.into.position()
                at.into.freeIfNeeded()
                framing = Framing.AwaitingHeader
                throw Http3StreamException(Http3Violation.FrameTruncatedAtEnd(seen))
            }
        }

    private suspend fun lendFor(
        wanting: Held.Wanting,
        timeout: Duration,
    ): Held =
        when (val got = source.lend(wanting.atLeast, timeout)) {
            is Lend.Bytes -> got
            Lend.Finished -> if (wanting.kept == 0) Held.Over else Held.Truncated(wanting.kept)
            is Lend.Reset -> Held.Broken(Http3StreamException(Http3Violation.StreamResetByPeer(got.peer)))
            is Lend.ConnectionGone -> if (wanting.kept == 0) Held.Broken(got.failure) else drained(got.failure, timeout)
        }

    // The connection ended with part of a frame kept: what it held for the stream is shown a piece at a time and not
    // joined, so it is joined here, and read from as the stream's last bytes.
    private suspend fun drained(
        failure: Exception,
        timeout: Duration,
    ): Held {
        var into = source.allocate(DRAIN_START_BYTES)
        try {
            while (true) {
                when (val got = source.lend(LendAtLeast.Any, timeout)) {
                    is Lend.Bytes -> {
                        into = grownFor(into, got.bytes.remaining(), Int.MAX_VALUE)
                        into.write(got.bytes)
                        source.giveBack(got.bytes)
                    }
                    is Lend.Ended -> {
                        into.resetForRead()
                        return Held.Drained(into, failure)
                    }
                }
            }
        } catch (e: Throwable) {
            into.freeIfNeeded()
            throw e
        }
    }

    // [into], or a larger copy of it, with room for [more] bytes; never more than [most] in all.
    private fun grownFor(
        into: PlatformBuffer,
        more: Int,
        most: Int,
    ): PlatformBuffer {
        if (into.remaining() >= more) return into
        val grown = source.allocate(maxOf(into.position() + more, minOf(into.limit().toLong() * 2, most.toLong()).toInt()))
        into.resetForRead()
        grown.write(into)
        into.freeIfNeeded()
        return grown
    }

    // The bytes from [from] on are a part of what is needed: they stay with the stream, and the next read waits for
    // [atLeast]. Bytes the connection held at its end are all there will be, so needing more is its end.
    private fun wantMore(
        holding: Held.Holding,
        from: Int,
        atLeast: LendAtLeast,
    ) {
        holding.bytes.position(from)
        held =
            when (holding) {
                is Lend.Bytes -> {
                    val kept = holding.bytes.remaining()
                    source.giveBack(holding.bytes)
                    Held.Wanting.of(atLeast, kept)
                }
                is Held.Drained -> {
                    holding.bytes.freeIfNeeded()
                    Held.Broken(holding.failure)
                }
            }
    }

    // Gives the stream back what follows the reader's position, so a next read of it, by this reader or another,
    // starts there.
    private fun handBack(holding: Held.Holding) {
        when (holding) {
            is Lend.Bytes -> {
                val kept = holding.bytes.remaining()
                source.giveBack(holding.bytes)
                held = Held.Wanting.of(LendAtLeast.Any, kept)
            }
            is Held.Drained -> Unit
        }
    }

    private fun decoded(wire: ReadBuffer): Http3Frame {
        val frame =
            try {
                Http3FrameCodec.decode(wire, DecodeContext.Empty)
            } catch (e: CancellationException) {
                wire.freeIfNeeded()
                throw e
            } catch (e: Http3StreamException) {
                wire.freeIfNeeded()
                throw e
            } catch (e: Throwable) {
                // Payload bytes past the framed length, or a structured frame that under-reads its own length, is
                // H3_FRAME_ERROR (RFC 9114 §7.1).
                wire.freeIfNeeded()
                throw Http3StreamException(Http3Violation.MalformedFrame(e))
            }
        borrowed =
            when (frame) {
                is Http3Frame.Data -> Borrowed.Frame(wire, frame.payload)
                is Http3Frame.Headers -> Borrowed.Frame(wire, frame.encodedFieldSection)
                is Http3Frame.PushPromise -> Borrowed.Frame(wire, frame.encodedFieldSection)
                is Http3Frame.Unknown -> Borrowed.Frame(wire, frame.payload)
                is Http3Frame.Settings, is Http3Frame.GoAway, is Http3Frame.MaxPushId, is Http3Frame.CancelPush -> {
                    wire.freeIfNeeded()
                    Borrowed.Nothing
                }
            }
        return frame
    }

    private fun endBorrow() {
        when (val now = borrowed) {
            Borrowed.Nothing -> return
            is Borrowed.Piece -> now.payload.freeIfNeeded()
            is Borrowed.Frame -> {
                // EMPTY_BUFFER is a shared singleton: never freed.
                if (now.payload !== ReadBuffer.EMPTY_BUFFER) now.payload.freeIfNeeded()
                now.wire.freeIfNeeded()
            }
        }
        borrowed = Borrowed.Nothing
    }

    /** Where in a frame the reader is. */
    private sealed interface Framing {
        /** Between frames: the next bytes start a frame header. */
        data object AwaitingHeader : Framing

        /** In a DATA payload with [left] bytes to come, [seen] of the frame read. */
        class InData(
            val left: Long,
            val seen: Long,
        ) : Framing

        /** Joining a frame of [whole] bytes, larger than a lend can hold, into [into] as its bytes arrive. */
        class Assembling(
            val into: PlatformBuffer,
            val whole: Int,
        ) : Framing
    }

    /** What the caller has borrowed from the last frame, freed when the borrow ends. */
    private sealed interface Borrowed {
        data object Nothing : Borrowed

        /** A piece of a DATA payload, a view of the lent bytes. */
        class Piece(
            val payload: ReadBuffer,
        ) : Borrowed

        /** A whole frame's [wire] bytes and the [payload] view of them the frame carries. */
        class Frame(
            val wire: ReadBuffer,
            val payload: ReadBuffer,
        ) : Borrowed
    }

    companion object {
        private const val DRAIN_START_BYTES = 4_096

        fun create(
            stream: ByteStream,
            pool: BufferPool,
            byteOrder: ByteOrder = ByteOrder.BIG_ENDIAN,
        ): Http3StreamReader = Http3StreamReader(ProcessorSource(stream, StreamProcessor.create(pool, byteOrder), pool))
    }
}

/** What a [Http3StreamReader] holds of its stream. */
internal sealed interface Held {
    /** Bytes the reader parses in. */
    sealed interface Holding : Held {
        val bytes: ReadBuffer
    }

    /** Nothing: the next lend waits for [atLeast] bytes, [kept] of them already given back unread. */
    class Wanting private constructor(
        val atLeast: LendAtLeast,
        val kept: Int,
    ) : Held {
        companion object {
            val ANY = Wanting(LendAtLeast.Any, 0)

            fun of(
                atLeast: LendAtLeast,
                kept: Int,
            ): Wanting = if (atLeast == LendAtLeast.Any && kept == 0) ANY else Wanting(atLeast, kept)
        }
    }

    /** What the connection held for the stream at its end, all of it, owned; [failure] once it is read. */
    class Drained(
        override val bytes: PlatformBuffer,
        val failure: Exception,
    ) : Holding

    /** The peer finished the stream between frames. */
    data object Over : Held

    /** The peer finished the stream with [kept] bytes of an incomplete frame given back. */
    class Truncated(
        val kept: Int,
    ) : Held

    /** The stream gives no more, as [failure] says. */
    class Broken(
        val failure: Exception,
    ) : Held
}

private fun Long.toTruncatedCount(): Int = coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

// The QUIC varint of [size] bytes at [index], read without moving the position.
private fun ReadBuffer.varIntAt(
    index: Int,
    size: Int,
): Long {
    var value = (get(index).toInt() and 0x3F).toLong()
    for (i in 1 until size) value = (value shl 8) or (get(index + i).toLong() and 0xFF)
    return value
}

private fun lengthOutOfRange(
    position: Int,
    length: Long,
): Http3StreamException =
    Http3StreamException(
        Http3Violation.MalformedFrame(
            DecodeException(
                fieldPath = "Http3Frame.length",
                bufferPosition = position,
                expected = "0..${Int.MAX_VALUE}",
                actual = length.toString(),
            ),
        ),
    )
