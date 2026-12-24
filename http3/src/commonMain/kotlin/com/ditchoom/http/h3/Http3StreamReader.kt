package com.ditchoom.http.h3

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.DecodeException
import com.ditchoom.buffer.codec.Decoder
import com.ditchoom.buffer.codec.FrameDetector
import com.ditchoom.buffer.codec.FrameSize
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.readBytes
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.http.h3.Http3FrameCodec
import com.ditchoom.http.h3.webtransport.WebTransportWire
import com.ditchoom.http.viewOf
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.QuicVarInt
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ReceivedFrame
import com.ditchoom.quic.ScopedRead
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlin.time.Duration

/**
 * Reads a stream of RFC 9114 §7.1 frames where the stream's bytes lie. Every frame but DATA is received whole in the
 * stream's own buffer and decoded there; a DATA frame's head is received alone and its payload is read in the pieces it
 * arrives in, none copied, each a [Http3Frame.Data] [nextFrame] returns.
 *
 * [nextFrame] returns null at the peer's FIN between frames; a FIN within a frame, or a reset, throws
 * [Http3StreamException], a reset with the peer's code. A connection that ends without the peer's FIN throws the
 * transport's close exception once the frames it held are read, never null.
 *
 * The payload of a returned DATA, HEADERS, PUSH_PROMISE or unknown frame is borrowed from the stream: read or copy it
 * before the next call, which (or [release]) ends the borrow. One reader reads one stream at a time.
 */
internal class Http3StreamReader(
    private val stream: H3Stream,
    private val frames: StreamFrames = StreamFrames.Any,
) : BlockedSection {
    private var framing: Framing = Framing.AwaitingHeader
    private var borrow: Borrow = Borrow.Nothing
    private var source: Source = Source.Stream
    private var over: Over = Over.No

    /**
     * The next frame, or a piece of a DATA frame, reading from the stream as needed; null once the stream has ended
     * between frames.
     */
    suspend fun nextFrame(timeout: Duration = Duration.INFINITE): Http3Frame? {
        endBorrow()
        while (true) {
            when (val ended = over) {
                Over.No -> Unit
                Over.Finished -> return null
                is Over.Failed -> throw ended.failure
            }
            when (val at = framing) {
                Framing.AwaitingHeader -> {
                    val start =
                        when (val from = source) {
                            is Source.Drained -> startIn(from)
                            Source.Stream -> {
                                val got =
                                    stream.reading {
                                        stream.receiveNext(
                                            FrameStarts,
                                            FrameStarts,
                                            MAX_RECEIVED_FRAME_BYTES.bytes,
                                            timeout,
                                        )
                                    }
                                when (got) {
                                    ScopedRead.End.PeerFinished -> {
                                        over = Over.Finished
                                        return null
                                    }
                                    is ScopedRead.NoData -> {
                                        drainOrFail(got, timeout)
                                        continue
                                    }
                                    is ReceivedFrame -> received(got.value)
                                }
                            }
                        }
                    when (start) {
                        is FrameStart.Whole -> return start.frame
                        is Framing.InData -> if (start.left == 0L) return Http3Frame.Data(ReadBuffer.EMPTY_BUFFER) else framing = start
                        is FrameStart.Refused -> fail(start.failure)
                        is FrameStart.Unreadable -> fail(frames.refusal(start))
                    }
                }
                is Framing.InData -> {
                    val bytes =
                        when (val from = source) {
                            is Source.Drained -> from.bytes.also { if (it.remaining() == 0) fail(from.failure) }
                            Source.Stream ->
                                when (val got = stream.reading { stream.readNextKeeping(ReadAtLeast.Any, timeout) }) {
                                    is ReadBuffer -> got
                                    ScopedRead.End.PeerFinished ->
                                        fail(Http3StreamException(Http3Violation.FrameTruncatedAtEnd(at.seen.bytes)))
                                    // What the connection held for the stream is lent a piece at a time: none is kept inside a payload.
                                    is ScopedRead.End.ConnectionEnded ->
                                        fail(Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(got.end)))
                                    is ScopedRead.NoData -> notRead(got, timeout)
                                    else -> error("a read answers bytes or why there are none") // unreachable: readNextKeeping's contract
                                }
                        }
                    val piece = minOf(at.left, bytes.remaining().toLong()).toInt()
                    // What the stream lent is read through a counted view, freed when the borrow ends; what the connection held
                    // for the stream is the reader's own, and a view of it is a slice of the storage that needs no freeing.
                    val payload = if (source === Source.Stream) bytes.readBytes(piece) else shareFree(bytes, piece)
                    framing = if (piece.toLong() == at.left) Framing.AwaitingHeader else Framing.InData(at.left - piece, at.seen + piece)
                    if (source === Source.Stream) borrow = Borrow.Piece(bytes, payload)
                    return Http3Frame.Data(payload)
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
            when (val ended = over) {
                Over.No -> Unit
                Over.Finished -> throw Http3StreamException(Http3Violation.VarIntTruncatedAtEnd)
                is Over.Failed -> throw ended.failure
            }
            when (val from = source) {
                is Source.Drained -> {
                    val value = varIntIn(from)
                    from.bytes.position(from.bytes.position() + QuicVarInt.lengthFromFirstByte(from.bytes[from.bytes.position()].toInt()))
                    return value
                }
                Source.Stream ->
                    when (val got = stream.reading { stream.receiveNext(VarIntCodec, VarIntCodec, MAX_VAR_INT_BYTES.bytes, timeout) }) {
                        ScopedRead.End.PeerFinished -> {
                            over = Over.Finished
                            throw Http3StreamException(Http3Violation.VarIntTruncatedAtEnd)
                        }
                        is ScopedRead.Broken -> fail(Http3StreamException(Http3Violation.VarIntTruncatedAtEnd))
                        is ScopedRead.NoData -> drainOrFail(got, timeout)
                        is ReceivedFrame -> {
                            val value = got.value
                            stream.receiveDone()
                            return value
                        }
                    }
            }
        }
    }

    /**
     * The value of the next QUIC varint **without consuming it**; null at a clean end of a stream with nothing left.
     * Throws [Http3StreamException] if the stream ends mid-varint or is reset. Demultiplexes a stream's leading varint
     * (e.g. a WebTransport bidirectional-stream signal) before it is read as HTTP/3 frames.
     */
    suspend fun peekVarInt(timeout: Duration = Duration.INFINITE): Long? {
        endBorrow()
        var atLeast = ReadAtLeast.Any
        while (true) {
            when (val ended = over) {
                Over.No -> Unit
                Over.Finished -> return null
                is Over.Failed -> throw ended.failure
            }
            when (val from = source) {
                is Source.Drained -> return varIntIn(from)
                Source.Stream ->
                    when (val got = stream.reading { stream.readNextKeeping(atLeast, timeout) }) {
                        is ReadBuffer -> {
                            val size = QuicVarInt.lengthFromFirstByte(got[got.position()].toInt())
                            val value = QuicVarInt.get(got, got.position())
                            stream.readKept(got)
                            if (value != QuicVarInt.NEEDS_MORE) return value
                            atLeast = ReadAtLeast.of(size.bytes)
                        }
                        ScopedRead.End.PeerFinished -> {
                            over = Over.Finished
                            return null
                        }
                        is ScopedRead.EndedShort ->
                            when (got.end) {
                                ScopedRead.End.PeerFinished -> fail(Http3StreamException(Http3Violation.VarIntTruncatedAtEnd))
                                is ScopedRead.End.PeerReset, is ScopedRead.End.ConnectionEnded -> drainOrFail(got.end, timeout)
                            }
                        is ScopedRead.NoData -> drainOrFail(got, timeout)
                        else -> error("a read answers bytes or why there are none") // unreachable: readNextKeeping's contract
                    }
            }
        }
    }

    /**
     * A copy of [section], a HEADERS frame's payload this reader lent, with the borrow ended: a section that must wait
     * for QPACK's encoder stream is watched with the stream free to be read (RFC 9204 §2.2.1). What the connection held
     * for a stream it ended is the reader's own and stays valid, so it is not copied.
     */
    override fun detach(section: ReadBuffer): ReadBuffer =
        when (source) {
            is Source.Drained -> section
            Source.Stream -> {
                val copy = stream.allocate(section.remaining().coerceAtLeast(1))
                copy.write(section)
                copy.resetForRead()
                endBorrow()
                copy
            }
        }

    override fun sectionsOf(streamId: Http3StreamId): StreamSections = stream.sections

    /**
     * Suspends until the peer resets the stream or the connection ends under it, and returns that failure; a stream the
     * peer finished is not abandoned, a section can still be completed, so that suspends on. Each wait is for more bytes
     * than the stream already holds and gives them back untouched, so what [nextFrame] reads next is unchanged.
     */
    override suspend fun awaitAbandoned(): Throwable {
        when (val from = source) {
            is Source.Drained -> return from.failure
            Source.Stream -> Unit
        }
        var held = 0
        while (held.bytes < ReadAtLeast.MAX_BYTES - 1.bytes) {
            when (val got = stream.reading { stream.readNextKeeping(ReadAtLeast.moreThan(held), Duration.INFINITE) }) {
                is ReadBuffer -> {
                    held = got.remaining()
                    stream.readKept(got)
                }
                is ScopedRead.End -> return abandonedBy(got)
                is ScopedRead.EndedShort -> return abandonedBy(got.end)
                // A read that gave up: nothing more will be learned from the stream.
                else -> break
            }
        }
        awaitCancellation()
    }

    /** The failure a section's stream that ended with [end] leaves; a finished one leaves none, so that suspends on. */
    private suspend fun abandonedBy(end: ScopedRead.End): Throwable =
        when (end) {
            ScopedRead.End.PeerFinished -> awaitCancellation()
            is ScopedRead.End.PeerReset -> Http3StreamException(Http3Violation.StreamResetByPeer(end.code.value))
            is ScopedRead.End.ConnectionEnded -> Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(end.end))
        }

    /** Ends the borrow, gives back what the reader holds and lets the stream go. Reads after it find no frames. */
    fun release() {
        endBorrow()
        when (val from = source) {
            is Source.Drained -> from.bytes.freeIfNeeded()
            Source.Stream -> Unit
        }
        source = Source.Stream
        framing = Framing.AwaitingHeader
        over = Over.Finished
    }

    private fun shareFree(
        bytes: ReadBuffer,
        size: Int,
    ): ReadBuffer {
        val at = bytes.position()
        val view = viewOf(bytes, at, at + size)
        bytes.position(at + size)
        return view
    }

    // A frame whose payload is a view of the stream's bytes keeps them until the borrow ends; every other is done with.
    private fun received(start: FrameStart): FrameStart {
        when (start) {
            is FrameStart.Whole ->
                when (start.frame) {
                    is Http3Frame.Data, is Http3Frame.Headers, is Http3Frame.PushPromise, is Http3Frame.Unknown,
                    is Http3Frame.PriorityUpdateRequest, is Http3Frame.PriorityUpdatePush,
                    -> borrow = Borrow.Frame
                    is Http3Frame.Settings, is Http3Frame.GoAway, is Http3Frame.MaxPushId, is Http3Frame.CancelPush -> stream.receiveDone()
                }
            is Framing.InData, is FrameStart.Refused, is FrameStart.Unreadable -> stream.receiveDone()
        }
        return start
    }

    // A reset, a broken frame or a passed deadline; the FIN and the connection's end where no caller met them first.
    private fun notRead(
        why: ScopedRead.NoData,
        timeout: Duration,
    ): Nothing =
        when (why) {
            is ScopedRead.EndedShort -> notRead(why.end, timeout)
            is ScopedRead.End.PeerReset -> fail(Http3StreamException(Http3Violation.StreamResetByPeer(why.code.value)))
            is ScopedRead.Broken -> fail(Http3StreamException(violationOf(why.failure)))
            ScopedRead.DeadlinePassed -> throw stream.readDeadlinePassed(timeout)
            ScopedRead.End.PeerFinished -> fail(Http3StreamException(Http3Violation.FrameTruncatedAtEnd(0.bytes)))
            is ScopedRead.End.ConnectionEnded -> fail(Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(why.end)))
        }

    // The connection's end leaves what it held to be read ([drain]); any other answer without bytes ends the reading.
    private suspend fun drainOrFail(
        why: ScopedRead.NoData,
        timeout: Duration,
    ) {
        val end = if (why is ScopedRead.EndedShort) why.end else why
        if (end is ScopedRead.End.ConnectionEnded) drain(end, timeout) else notRead(end, timeout)
    }

    // The connection ended with part of a frame kept: what it held for the stream is lent a piece at a time and not
    // joined, so it is joined here and read from as the stream's last bytes.
    private suspend fun drain(
        ended: ScopedRead.End.ConnectionEnded,
        timeout: Duration,
    ) {
        val failure = Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(ended.end))
        var into: PlatformBuffer = stream.allocate(DRAIN_START_BYTES)
        try {
            while (true) {
                val got = stream.reading { stream.readNextKeeping(ReadAtLeast.Any, timeout) }
                if (got !is ReadBuffer) break
                into = grownFor(into, got.remaining())
                into.write(got)
                stream.readKept(got)
            }
        } catch (e: Throwable) {
            into.freeIfNeeded()
            throw e
        }
        into.resetForRead()
        if (into.remaining() == 0) {
            into.freeIfNeeded()
            fail(failure)
        }
        source = Source.Drained(into, failure)
    }

    // [into], or a larger copy of it, with room for [more] bytes.
    private fun grownFor(
        into: PlatformBuffer,
        more: Int,
    ): PlatformBuffer {
        if (into.remaining() >= more) return into
        val grown = stream.allocate(maxOf(into.position() + more, into.limit() * 2))
        into.resetForRead()
        grown.write(into)
        into.freeIfNeeded()
        return grown
    }

    // The next frame of what the connection held: whole, or the connection's end.
    private fun startIn(drained: Source.Drained): FrameStart {
        val bytes = drained.bytes
        val total =
            FrameStarts.sizeIn(bytes).foldTotal(
                declared = { it },
                needsMoreData = { fail(drained.failure) },
                unframed = { fail(drained.failure) },
            )
        if (total > bytes.remaining()) fail(drained.failure)
        val size = total.toInt()
        val start = bytes.position()
        val limit = bytes.limit()
        bytes.setLimit(start + size)
        val frame = FrameStarts.decode(bytes, DecodeContext.Empty)
        bytes.setLimit(limit)
        bytes.position(start + size)
        return frame
    }

    // The varint at the position of what the connection held, unmoved: whole, or the connection's end.
    private fun varIntIn(drained: Source.Drained): Long {
        val bytes = drained.bytes
        if (bytes.remaining() == 0) fail(drained.failure)
        val value = QuicVarInt.get(bytes, bytes.position())
        if (value == QuicVarInt.NEEDS_MORE) fail(drained.failure)
        return value
    }

    private fun fail(failure: Exception): Nothing {
        over = Over.Failed(failure)
        throw failure
    }

    private fun endBorrow() {
        when (val now = borrow) {
            Borrow.Nothing -> return
            Borrow.Frame -> stream.receiveDone()
            is Borrow.Piece -> {
                // The payload is a counted view of the lent bytes: a pooled chunk goes back only once the view is released too.
                now.payload.freeIfNeeded()
                stream.readKept(now.bytes)
            }
        }
        borrow = Borrow.Nothing
    }

    /** What the caller has borrowed from the stream, given back when the borrow ends. */
    private sealed interface Borrow {
        data object Nothing : Borrow

        /** A whole frame the stream holds until its receive is done. */
        data object Frame : Borrow

        /** [bytes] the stream lent, and [payload], the piece of a DATA payload read from them. */
        class Piece(
            val bytes: ReadBuffer,
            val payload: ReadBuffer,
        ) : Borrow
    }

    /** Where the reader's bytes come from: the stream, or what the connection held for it at its end. */
    private sealed interface Source {
        data object Stream : Source

        /** All the connection held, owned; [failure] once it is read. */
        class Drained(
            val bytes: PlatformBuffer,
            val failure: Exception,
        ) : Source
    }

    /** Whether the stream gives more: it does, it finished between frames, or it ended as [Failed.failure] says. */
    private sealed interface Over {
        data object No : Over

        data object Finished : Over

        class Failed(
            val failure: Exception,
        ) : Over
    }

    private companion object {
        const val DRAIN_START_BYTES = 4_096

        /** The most bytes a QUIC varint takes. */
        const val MAX_VAR_INT_BYTES = 8
    }
}

/** Where in a frame a [Http3StreamReader] is. */
internal sealed interface Framing {
    /** Between frames: the next bytes start a frame header. */
    data object AwaitingHeader : Framing

    /** In a DATA payload with [left] bytes to come, [seen] of the frame read; a DATA frame's head starts one. */
    class InData(
        val left: Long,
        val seen: Long,
    ) : Framing,
        FrameStart
}

/** What a reader's stream may carry, which settles what a frame it cannot decode is. */
internal enum class StreamFrames {
    /** Any stream: a frame that does not decode is H3_FRAME_ERROR (RFC 9114 §7.1). */
    Any,

    /** A request or response stream: HEADERS, DATA and PUSH_PROMISE only, so a control frame there is H3_FRAME_UNEXPECTED however it reads (§7.2). */
    Message,
    ;

    fun refusal(unreadable: FrameStart.Unreadable): Http3StreamException =
        if (this == Message && unreadable.type in CONTROL_ONLY) {
            Http3StreamException(Http3Violation.UnexpectedFrame(unreadable.type, Http3FrameContext.MESSAGE_STREAM))
        } else {
            unreadable.failure
        }

    private companion object {
        // CANCEL_PUSH, SETTINGS, GOAWAY, MAX_PUSH_ID (§7.2.3, §7.2.4, §7.2.6, §7.2.7).
        val CONTROL_ONLY = longArrayOf(0x03, 0x04, 0x07, 0x0d).toSet()
    }
}

/** How a frame starts, as [FrameStarts] decodes it: a DATA frame's head as the [Framing.InData] its payload is read in. */
internal sealed interface FrameStart {
    /** Any other frame, whole. */
    class Whole(
        val frame: Http3Frame,
    ) : FrameStart

    /** A frame of [type] whose payload does not decode, as [failure] says; what that is depends on the stream it is on. */
    class Unreadable(
        val type: Long,
        val failure: Http3StreamException,
    ) : FrameStart

    /** A frame this reader never reads, as [failure] says. */
    class Refused(
        val failure: Http3StreamException,
    ) : FrameStart
}

/**
 * The frames of an HTTP/3 stream as a receive takes them: a DATA frame's head alone, any other frame whole. A frame
 * refused for what its head says is taken as its head alone and decoded as [FrameStart.Refused]: the refusal is
 * HTTP/3's, and the stream is left as it is.
 */
internal object FrameStarts : Decoder<FrameStart>, FrameDetector {
    override fun frameSize(
        stream: StreamProcessor,
        baseOffset: Int,
    ): FrameSize = frameSize(stream.available() - baseOffset) { stream.peekByte(baseOffset + it).toInt() and 0xFF }

    /** [frameSize] of the frame at [bytes]' position. */
    fun sizeIn(bytes: ReadBuffer): FrameSize = frameSize(bytes.remaining()) { bytes[bytes.position() + it].toInt() and 0xFF }

    override fun decode(
        buffer: ReadBuffer,
        context: DecodeContext,
    ): FrameStart {
        val start = buffer.position()
        val typeBytes = QuicVarInt.lengthFromFirstByte(buffer[start].toInt())
        val type = QuicVarInt.get(buffer, start)
        // WT_STREAM has no length: it is refused on its type alone, before a length that is not there.
        if (type == WebTransportWire.WT_BIDI_STREAM_SIGNAL) {
            return FrameStart.Refused(Http3StreamException(Http3Violation.WebTransportStreamSignalOutOfPlace))
        }
        val headerBytes = typeBytes + QuicVarInt.lengthFromFirstByte(buffer[start + typeBytes].toInt())
        val length = QuicVarInt.get(buffer, start + typeBytes)
        if (length > Int.MAX_VALUE) return FrameStart.Refused(lengthOutOfRange(start + typeBytes, length))
        if (headerBytes + length > Int.MAX_VALUE) {
            return FrameStart.Refused(Http3StreamException(Http3Violation.FrameSizeExceedsAddressableRange))
        }
        if (type == Http3FrameType.DATA) {
            buffer.position(start + headerBytes)
            return Framing.InData(length, headerBytes.toLong())
        }
        if (headerBytes + length > MAX_RECEIVED_FRAME_BYTES) {
            return FrameStart.Refused(
                Http3StreamException(Http3Violation.FrameOverReadBound((headerBytes + length).bytes, MAX_RECEIVED_FRAME_BYTES.bytes)),
            )
        }
        return try {
            FrameStart.Whole(Http3FrameCodec.decode(buffer, context))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Http3StreamException) {
            if (e.violation is Http3Violation.MalformedFrame) FrameStart.Unreadable(type, e) else FrameStart.Refused(e)
        } catch (e: Throwable) {
            // Our own bug is not the peer's frame: rethrown as it is.
            if (!isMalformedInput(e)) throw e
            // Payload bytes past the framed length, or a structured frame that under-reads its own length, is
            // H3_FRAME_ERROR (RFC 9114 §7.1).
            FrameStart.Unreadable(type, Http3StreamException(Http3Violation.MalformedFrame(e)))
        }
    }

    // The bytes the frame at the start of [available] takes in one piece: a DATA frame's head, any other frame whole,
    // or the head alone of a frame refused for what its head says.
    private inline fun frameSize(
        available: Int,
        byteAt: (Int) -> Int,
    ): FrameSize {
        if (available <= 0) return FrameSize.NeedsMoreData
        val typeBytes = QuicVarInt.lengthFromFirstByte(byteAt(0))
        if (available < typeBytes) return FrameSize.NeedsMoreData
        val type = QuicVarInt.peek(0, available, byteAt)
        if (type == WebTransportWire.WT_BIDI_STREAM_SIGNAL) return FrameSize.declared(typeBytes, 0L)
        val head = headSize(available, byteAt)
        val headBytes = head.foldTotal(declared = { it.toInt() }, needsMoreData = { return head }, unframed = { return head })
        if (type == Http3FrameType.DATA) return head
        val length = QuicVarInt.peek(typeBytes, available, byteAt)
        return if (length > MAX_RECEIVED_FRAME_BYTES - headBytes) head else FrameSize.declared(headBytes, length)
    }
}

/** What a receive that broke a frame's rule means to HTTP/3. */
private fun violationOf(failure: QuicFrameFailure): Http3Violation =
    when (failure) {
        is QuicFrameFailure.Truncated -> Http3Violation.FrameTruncatedAtEnd(failure.heldBytes)
        is QuicFrameFailure.Oversized -> Http3Violation.FrameOverReadBound(failure.declaredBytes, failure.capBytes)
        is QuicFrameFailure.Rejected ->
            (failure.rejection as? Http3StreamException)?.violation
                ?: Http3Violation.MalformedFrame(failure.rejection)
        // HTTP/3's own bounds are within what a stream holds, so BoundOutOfRange is not met here.
        is QuicFrameFailure.Unsized, QuicFrameFailure.Unframed, is QuicFrameFailure.BoundOutOfRange -> Http3Violation.MalformedFrame()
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
