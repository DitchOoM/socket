@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ByteCount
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
import com.ditchoom.quic.WaitEnd
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration

/**
 * Reads a stream of RFC 9114 §7.1 frames where the stream's bytes lie. Every frame HTTP/3 knows but DATA is received whole in the
 * stream's own buffer and decoded there; a DATA frame's head is received alone and its payload is read in the pieces it
 * arrives in, none copied, each a [Http3Frame.Data] [nextFrame] returns. A frame of an unknown type is its head alone too: its payload
 * is passed over as it arrives, so none of it is ever held.
 *
 * [nextFrame] returns null at the peer's FIN between frames; a FIN within a frame, or a reset, throws
 * [Http3StreamException], a reset with the peer's code. A connection that ends without the peer's FIN throws the
 * transport's close exception once the frames it held are read, never null.
 *
 * The payload of a returned DATA, HEADERS or PUSH_PROMISE frame is borrowed from the stream: read or copy it
 * before the next call, which (or [release]) ends the borrow. One reader reads one stream at a time.
 *
 * Every read here is given the [WaitEnd] of the call it is made for ([H3Stream.waiting]) and throws [WaitPassed] once that came: what was
 * received until then is kept, and the next read goes on from it.
 */
internal open class Http3StreamReader(
    private val stream: H3Stream,
    private var frames: StreamFrames = StreamFrames.Any,
) : BlockedSection {
    /** How the frames of this stream start, and how long a field section may be. */
    protected open val starts: FrameHeads get() = FrameStarts

    @kotlin.concurrent.Volatile
    private var framing: Framing = Framing.AwaitingHeader
    private var borrow: Borrow = Borrow.Nothing
    private var source: Source = Source.Stream

    @kotlin.concurrent.Volatile
    private var over: Over = Over.No
    private var ignored = IgnoredInput.Nothing

    /** The clock of the reader's stream: what its waits and its body's bounded reads are measured on. */
    val clock: com.ditchoom.sansio.Clock get() = stream.clock

    /** [H3Stream.begins] of the reader's stream. */
    fun begins(wait: Duration): WaitEnd = stream.begins(wait)

    /** [H3Stream.readDeadlinePassed] of the reader's stream. */
    fun readDeadlinePassed(wait: Duration): Http3TransportException = stream.readDeadlinePassed(wait)

    /** [H3Stream.isOver] of the reader's stream. */
    fun isOver(until: WaitEnd): Boolean = stream.isOver(until)

    /** [H3Stream.waiting] of the reader's stream. */
    inline fun <T> waiting(
        wait: () -> Duration,
        read: (WaitEnd) -> T,
    ): T = stream.waiting(wait, read)

    /**
     * The next frame, or a piece of a DATA frame, reading from the stream as needed; null once the stream has ended between frames. What
     * [reading] says is ignored is passed over. Of an unknown type that is not, the frame is returned without its payload, which the next call
     * passes over.
     */
    suspend fun nextFrame(until: WaitEnd = WaitEnd.Never): Http3Frame? {
        endBorrow()
        while (true) {
            when (val ended = over) {
                Over.No -> Unit
                Over.Finished, Over.Released -> return null
                is Over.Failed -> throw ended.failure
            }
            when (ignored.next()) {
                BeforeReading.Nothing -> Unit
                BeforeReading.OthersTurn -> {
                    // What arrived is taken whatever the wait; it is looked at after each turn's worth of it, and when nothing more is there.
                    yield()
                    if (stream.isOver(until)) throw WaitPassed()
                }
                BeforeReading.GiveUp -> fail(Http3StreamException(onlyIgnored()))
            }
            when (val at = framing) {
                Framing.AwaitingHeader -> {
                    val start =
                        when (val from = source) {
                            is Source.Drained -> startIn(from)
                            Source.Stream -> {
                                val got =
                                    stream.reading {
                                        stream.receiveNext(starts, starts, MAX_RECEIVED_FRAME_BYTES.bytes, until)
                                    }
                                when (got) {
                                    ScopedRead.End.PeerFinished -> {
                                        over = Over.Finished
                                        return null
                                    }
                                    is ScopedRead.NoData -> {
                                        drainOrFail(got, until)
                                        continue
                                    }
                                    is ReceivedFrame -> received(got.value)
                                }
                            }
                        }
                    when (start) {
                        is FrameStart.Whole -> {
                            if (start.frame is Http3Frame.Headers) stream.sectionWaits(until)
                            return start.frame
                        }
                        is Framing.InData ->
                            if (start.left != 0L) {
                                framing = start
                            } else if (frames.ignoresEmptyData) {
                                ignore(0)
                            } else {
                                return Http3Frame.Data(ReadBuffer.EMPTY_BUFFER)
                            }
                        is Framing.InUnknown -> {
                            if (start.left != 0L) framing = start
                            if (!frames.ignores(start.type)) return Http3Frame.Unknown(start.type, ReadBuffer.EMPTY_BUFFER)
                            ignore(0)
                        }
                        is FrameStart.Refused -> fail(start.failure)
                        is FrameStart.Unreadable -> fail(frames.refusal(start))
                    }
                }
                is Framing.InPayload -> {
                    val bytes =
                        when (val from = source) {
                            is Source.Drained -> from.bytes.also { if (it.remaining() == 0) fail(from.failure) }
                            // Its own statement: a call that takes the read as an argument keeps its receiver on the stack across the wait, and the
                            // suspended frame then holds one more reference (8 B a DATA chunk with the objects' alignment).
                            Source.Stream -> {
                                val got = stream.reading { stream.readNextKeeping(ReadAtLeast.Any, until) }
                                payloadIn(got, at)
                            }
                        }
                    val piece = minOf(at.left, bytes.remaining().toLong()).toInt()
                    framing = if (piece.toLong() == at.left) Framing.AwaitingHeader else at.after(piece)
                    when (at) {
                        is Framing.InData -> {
                            // What the stream lent is read through a counted view, freed when the borrow ends; what the connection held
                            // for the stream is the reader's own, and a view of it is a slice of the storage that needs no freeing.
                            val payload = if (source === Source.Stream) bytes.readBytes(piece) else shareFree(bytes, piece)
                            if (source === Source.Stream) borrow = Borrow.Piece(bytes, payload)
                            ignored.progress()
                            return Http3Frame.Data(payload)
                        }
                        is Framing.InUnknown -> {
                            bytes.position(bytes.position() + piece)
                            if (source === Source.Stream) stream.readKept(bytes)
                            ignore(piece)
                        }
                    }
                }
                is Framing.OfSection -> {
                    framing = Framing.AwaitingHeader
                    // Let go by a release meanwhile: the reader has ended.
                    if (!at.claim()) return null
                    borrow = Borrow.Section(at.section)
                    stream.sectionWaits(until)
                    return Http3Frame.Headers(at.section)
                }
            }
        }
    }

    /** The bytes of a payload that [got], a read of the stream [at] it, answered. */
    private fun payloadIn(
        got: Any,
        at: Framing.InPayload,
    ): ReadBuffer =
        when (got) {
            is ReadBuffer -> got
            ScopedRead.End.PeerFinished -> fail(Http3StreamException(Http3Violation.Frame.FrameTruncatedAtEnd(at.seen.bytes)))
            // What the connection held for the stream is lent a piece at a time: none is kept inside a payload.
            is ScopedRead.End.ConnectionEnded -> fail(Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(got.end)))
            is ScopedRead.NoData -> notRead(got)
            else -> error("a read answers bytes or why there are none") // unreachable: readNextKeeping's contract
        }

    /**
     * From here on the stream carries [next], which says what [nextFrame] ignores. What came before, a message's head or the peer's SETTINGS,
     * is something between what was ignored before it and what is after.
     */
    fun reading(next: StreamFrames): Http3StreamReader {
        if (next != frames) {
            frames = next
            ignored.progress()
        }
        return this
    }

    /**
     * [frame], just read, says nothing to whoever waits: enough of such frames and the peer is given up. A request's new priority is heeded,
     * and a busy client sends one for each request: those count for the others' turn alone.
     */
    fun ignore(frame: Http3Frame) =
        when (frame) {
            is Http3Frame.PriorityUpdateRequest -> discarded(frame.priorityFieldValue.remaining())
            is Http3Frame.PriorityUpdatePush, is Http3Frame.Headers, is Http3Frame.PushPromise, is Http3Frame.Data,
            is Http3Frame.Settings, is Http3Frame.GoAway, is Http3Frame.MaxPushId, is Http3Frame.CancelPush, is Http3Frame.Unknown,
            -> ignore(0)
        }

    /** As [ignore] of a frame with [payload] bytes. */
    fun ignore(payload: Int) = counting().ignore(payload)

    /** [bytes] of content were read that nobody wants. */
    fun discarded(bytes: Int) = counting().discard(bytes)

    private fun counting(): IgnoredInput {
        if (ignored === IgnoredInput.Nothing) ignored = IgnoredInput(stream.clock)
        return ignored
    }

    /**
     * Reads a single QUIC varint (RFC 9000 §16): the stream-type prefix that precedes the frames on a unidirectional
     * stream (RFC 9114 §6.2). Throws [Http3StreamException] if the stream ends before a whole varint or is reset.
     */
    suspend fun nextVarInt(until: WaitEnd = WaitEnd.Never): Long {
        endBorrow()
        while (true) {
            when (val ended = over) {
                Over.No -> Unit
                Over.Finished, Over.Released -> throw Http3StreamException(Http3Violation.Frame.VarIntTruncatedAtEnd)
                is Over.Failed -> throw ended.failure
            }
            when (val from = source) {
                is Source.Drained -> {
                    val value = varIntIn(from)
                    from.bytes.position(from.bytes.position() + QuicVarInt.lengthFromFirstByte(from.bytes[from.bytes.position()].toInt()))
                    return value
                }
                Source.Stream ->
                    when (val got = stream.reading { stream.receiveNext(VarIntCodec, VarIntCodec, MAX_VAR_INT_BYTES.bytes, until) }) {
                        ScopedRead.End.PeerFinished -> {
                            over = Over.Finished
                            throw Http3StreamException(Http3Violation.Frame.VarIntTruncatedAtEnd)
                        }
                        is ScopedRead.Broken -> fail(Http3StreamException(Http3Violation.Frame.VarIntTruncatedAtEnd))
                        is ScopedRead.NoData -> drainOrFail(got, until)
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
    suspend fun peekVarInt(until: WaitEnd = WaitEnd.Never): Long? {
        endBorrow()
        var atLeast = ReadAtLeast.Any
        while (true) {
            when (val ended = over) {
                Over.No -> Unit
                Over.Finished, Over.Released -> return null
                is Over.Failed -> throw ended.failure
            }
            when (val from = source) {
                is Source.Drained -> return varIntIn(from)
                Source.Stream ->
                    when (val got = stream.reading { stream.readNextKeeping(atLeast, until) }) {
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
                                ScopedRead.End.PeerFinished -> fail(Http3StreamException(Http3Violation.Frame.VarIntTruncatedAtEnd))
                                is ScopedRead.End.PeerReset, is ScopedRead.End.ConnectionEnded -> drainOrFail(got.end, until)
                            }
                        is ScopedRead.NoData -> drainOrFail(got, until)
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
     * Suspends until the peer resets the stream, the connection ends under it, or the wait of the read that brought the section passed; a
     * stream the peer finished is not abandoned, a section can still be completed, so that suspends on. Each wait is for more bytes
     * than the stream already holds and gives them back untouched, so what [nextFrame] reads next is unchanged.
     */
    override suspend fun awaitOver(): SectionOver {
        when (val from = source) {
            is Source.Drained -> return SectionOver.Abandoned(from.failure)
            Source.Stream -> Unit
        }
        val until = stream.sectionWait
        var held = 0
        while (held.bytes < ReadAtLeast.MAX_BYTES - 1.bytes) {
            when (val got = stream.reading { stream.readNextKeeping(ReadAtLeast.moreThan(held), until) }) {
                is ReadBuffer -> {
                    held = got.remaining()
                    stream.readKept(got)
                }
                is ScopedRead.End -> return overBy(got, until)
                is ScopedRead.EndedShort -> return overBy(got.end, until)
                // The wait passed, or a read that gave up: nothing more will be learned from the stream.
                else -> break
            }
        }
        return stream.passed(until)
    }

    /** What the [end] of a section's stream makes of its wait: a finished one goes on, for nobody will say more on it. */
    private suspend fun overBy(
        end: ScopedRead.End,
        until: WaitEnd,
    ): SectionOver =
        when (end) {
            ScopedRead.End.PeerFinished -> stream.passed(until)
            is ScopedRead.End.PeerReset ->
                SectionOver.Abandoned(Http3StreamException(Http3Violation.StreamResetByPeer(end.code.value)))
            is ScopedRead.End.ConnectionEnded ->
                SectionOver.Abandoned(Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(end.end)))
        }

    /**
     * [section], which [detach] made, still waits for the encoder stream though its read does not: the next read is given it again. Of a reader
     * that was released meanwhile it is let go at once, as [release] lets go of one it holds: freed, and the encoder told, once.
     */
    override fun hold(section: ReadBuffer) {
        val held = Framing.OfSection(section)
        framing = held
        if (over === Over.Released) letGo(held)
    }

    private fun letGo(held: Framing.OfSection) {
        if (!held.claim()) return
        held.section.freeIfNeeded()
        stream.sectionLetGo()
    }

    /** Ends the borrow, gives back what the reader holds and lets the stream go. Reads after it find no frames. */
    fun release() {
        // First, so that a section held from now on is let go by whoever holds it.
        over = Over.Released
        endBorrow()
        when (val from = source) {
            is Source.Drained -> from.bytes.freeIfNeeded()
            Source.Stream -> Unit
        }
        when (val at = framing) {
            is Framing.OfSection -> letGo(at)
            Framing.AwaitingHeader, is Framing.InPayload -> Unit
        }
        source = Source.Stream
        framing = Framing.AwaitingHeader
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
            is Framing.InPayload, is FrameStart.Refused, is FrameStart.Unreadable -> stream.receiveDone()
        }
        return start
    }

    // A reset, a broken frame or a passed deadline; the FIN and the connection's end where no caller met them first.
    private fun notRead(why: ScopedRead.NoData): Nothing =
        when (why) {
            is ScopedRead.EndedShort -> notRead(why.end)
            is ScopedRead.End.PeerReset -> fail(Http3StreamException(Http3Violation.StreamResetByPeer(why.code.value)))
            is ScopedRead.Broken -> fail(Http3StreamException(violationOf(why.failure)))
            ScopedRead.DeadlinePassed -> throw WaitPassed()
            ScopedRead.End.PeerFinished -> fail(Http3StreamException(Http3Violation.Frame.FrameTruncatedAtEnd(0.bytes)))
            is ScopedRead.End.ConnectionEnded -> fail(Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(why.end)))
        }

    // The connection's end leaves what it held to be read ([drain]); any other answer without bytes ends the reading.
    private suspend fun drainOrFail(
        why: ScopedRead.NoData,
        until: WaitEnd,
    ) {
        val end = if (why is ScopedRead.EndedShort) why.end else why
        if (end is ScopedRead.End.ConnectionEnded) drain(end, until) else notRead(end)
    }

    // The connection ended with part of a frame kept: what it held for the stream is lent a piece at a time and not
    // joined, so it is joined here and read from as the stream's last bytes.
    private suspend fun drain(
        ended: ScopedRead.End.ConnectionEnded,
        until: WaitEnd,
    ) {
        val failure = Http3TransportException(Http3TransportFailure.Gone.ConnectionEnded(ended.end))
        var into: PlatformBuffer = stream.allocate(DRAIN_START_BYTES)
        try {
            while (true) {
                val got = stream.reading { stream.readNextKeeping(ReadAtLeast.Any, until) }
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
            starts.sizeIn(bytes).foldTotal(
                declared = { it },
                needsMoreData = { fail(drained.failure) },
                unframed = { fail(drained.failure) },
            )
        if (total > bytes.remaining()) fail(drained.failure)
        val size = total.toInt()
        val start = bytes.position()
        val limit = bytes.limit()
        bytes.setLimit(start + size)
        val frame = starts.decode(bytes, DecodeContext.Empty)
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
            is Borrow.Section -> now.section.freeIfNeeded()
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

        /** A HEADERS frame's payload that is the reader's own, for the stream was read on since. */
        class Section(
            val section: ReadBuffer,
        ) : Borrow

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

        /** [release] was called: the reader gives nothing and holds nothing. */
        data object Released : Over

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

    /** In a payload that is read in the pieces it arrives in, with [left] bytes to come, [seen] of the frame read; the frame's head starts one. */
    sealed interface InPayload :
        Framing,
        FrameStart {
        val left: Long
        val seen: Long

        /** The rest, once [piece] more bytes were read. */
        fun after(piece: Int): InPayload
    }

    /** In a DATA payload. */
    class InData(
        override val left: Long,
        override val seen: Long,
    ) : InPayload {
        override fun after(piece: Int) = InData(left - piece, seen + piece)
    }

    /** In the payload of a frame of the unknown [type], which is passed over. */
    class InUnknown(
        val type: Long,
        override val left: Long,
        override val seen: Long,
    ) : InPayload {
        override fun after(piece: Int) = InUnknown(type, left - piece, seen + piece)
    }

    /** Between frames, with a HEADERS frame's [section] read and not decoded yet: it is given again before anything is received. */
    class OfSection(
        val section: ReadBuffer,
    ) : Framing {
        private val claimed = AtomicInt(0)

        /** True once: whoever it is, the reader's next read or its release, owns the section from here on. */
        fun claim(): Boolean = claimed.compareAndSet(0, 1)
    }
}

/** What a reader's stream may carry next, which settles what a frame it cannot decode is and which frames it ignores (RFC 9114 §9). */
internal enum class StreamFrames {
    /** Any stream: a frame that does not decode is H3_FRAME_ERROR (RFC 9114 §7.1), and one of an unknown type is returned. */
    Any,

    /** As [Any], but of the unknown types only the reserved ones are returned, which are an error (§7.2.8). */
    Known,

    /** A request or response stream: HEADERS, DATA and PUSH_PROMISE only, so a control frame there is H3_FRAME_UNEXPECTED however it reads (§7.2). */
    Message,

    /** As [Message], after its head: DATA without a byte is ignored too. */
    Content,
    ;

    /** Whether a frame of the unknown [type] is passed over. */
    fun ignores(type: Long): Boolean = this != Any && !Http3FrameType.isReservedHttp2(type)

    val ignoresEmptyData: Boolean get() = this == Content

    fun refusal(unreadable: FrameStart.Unreadable): Http3StreamException =
        if ((this == Message || this == Content) && unreadable.type in CONTROL_ONLY) {
            Http3StreamException(Http3Violation.Placement.UnexpectedFrame(unreadable.type, Http3FrameContext.MESSAGE_STREAM))
        } else {
            unreadable.failure
        }

    private companion object {
        // CANCEL_PUSH, SETTINGS, GOAWAY, MAX_PUSH_ID (§7.2.3, §7.2.4, §7.2.6, §7.2.7).
        val CONTROL_ONLY = longArrayOf(0x03, 0x04, 0x07, 0x0d).toSet()
    }
}

/**
 * How a frame starts, as [FrameHeads] decodes it: the head of a DATA frame, or of one of an unknown type, as the [Framing] its payload is
 * read in.
 */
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
 * The frames of an HTTP/3 stream as a receive takes them: the head alone of a DATA frame and of one of an unknown type, any other frame whole. A frame
 * refused for what its head says is taken as its head alone and decoded as [FrameStart.Refused]: the refusal is
 * HTTP/3's, and the stream is left as it is. A field section whose frame says it is longer than [mostSection] is refused so.
 */
internal open class FrameHeads(
    private val mostSection: ByteCount,
) : Decoder<FrameStart>,
    FrameDetector {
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
            return FrameStart.Refused(Http3StreamException(Http3Violation.WebTransportH3.WebTransportStreamSignalOutOfPlace))
        }
        val headerBytes = typeBytes + QuicVarInt.lengthFromFirstByte(buffer[start + typeBytes].toInt())
        val length = QuicVarInt.get(buffer, start + typeBytes)
        if (!Http3FrameType.isKnown(type)) {
            buffer.position(start + headerBytes)
            return Framing.InUnknown(type, length, headerBytes.toLong())
        }
        if (length > Int.MAX_VALUE) return FrameStart.Refused(lengthOutOfRange(start + typeBytes, length))
        if (headerBytes + length > Int.MAX_VALUE) {
            return FrameStart.Refused(Http3StreamException(Http3Violation.Frame.FrameSizeExceedsAddressableRange))
        }
        if (type == Http3FrameType.DATA) {
            buffer.position(start + headerBytes)
            return Framing.InData(length, headerBytes.toLong())
        }
        if (type == Http3FrameType.HEADERS && length > mostSection.inWholeBytes) {
            return FrameStart.Refused(Http3StreamException(Http3Violation.Fields.FieldSectionTooLarge(mostSection)))
        }
        if (headerBytes + length > MAX_RECEIVED_FRAME_BYTES) {
            return FrameStart.Refused(
                Http3StreamException(Http3Violation.Abuse.FrameOverReadBound((headerBytes + length).bytes, MAX_RECEIVED_FRAME_BYTES.bytes)),
            )
        }
        return try {
            FrameStart.Whole(Http3FrameCodec.decode(buffer, context))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Http3StreamException) {
            if (e.violation is Http3Violation.Frame.MalformedFrame) FrameStart.Unreadable(type, e) else FrameStart.Refused(e)
        } catch (e: Throwable) {
            // Our own bug is not the peer's frame: rethrown as it is.
            if (!isMalformedInput(e)) throw e
            // Payload bytes past the framed length, or a structured frame that under-reads its own length, is
            // H3_FRAME_ERROR (RFC 9114 §7.1).
            FrameStart.Unreadable(type, Http3StreamException(Http3Violation.Frame.MalformedFrame(e)))
        }
    }

    // The bytes the frame at the start of [available] takes in one piece: the head of a DATA frame or of one of an unknown type, any other
    // frame whole, or the head alone of a frame refused for what its head says.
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
        if (type == Http3FrameType.DATA || !Http3FrameType.isKnown(type)) return head
        val length = QuicVarInt.peek(typeBytes, available, byteAt)
        val most = if (type == Http3FrameType.HEADERS) mostSection.inWholeBytes else Long.MAX_VALUE
        return if (length > minOf(most, MAX_RECEIVED_FRAME_BYTES.toLong() - headBytes)) head else FrameSize.declared(headBytes, length)
    }
}

/** The reader of a request's stream, whose field sections are bounded by [starts]: their frame is refused for its length, before any of it is taken. */
internal class RequestStreamReader(
    stream: H3Stream,
    override val starts: FrameHeads,
) : Http3StreamReader(stream, StreamFrames.Message)

/** [FrameHeads] for a reader with no limit of its own on a field section. */
internal object FrameStarts : FrameHeads(MAX_RECEIVED_FRAME_BYTES.bytes)

/** What a receive that broke a frame's rule means to HTTP/3. */
private fun violationOf(failure: QuicFrameFailure): Http3Violation =
    when (failure) {
        is QuicFrameFailure.Truncated -> Http3Violation.Frame.FrameTruncatedAtEnd(failure.heldBytes)
        is QuicFrameFailure.Oversized -> Http3Violation.Abuse.FrameOverReadBound(failure.declaredBytes, failure.capBytes)
        is QuicFrameFailure.Rejected ->
            (failure.rejection as? Http3StreamException)?.violation
                ?: Http3Violation.Frame.MalformedFrame(failure.rejection)
        // HTTP/3's own bounds are within what a stream holds, so BoundOutOfRange is not met here.
        is QuicFrameFailure.Unsized, QuicFrameFailure.Unframed, is QuicFrameFailure.BoundOutOfRange -> Http3Violation.Frame.MalformedFrame()
    }

private fun lengthOutOfRange(
    position: Int,
    length: Long,
): Http3StreamException =
    Http3StreamException(
        Http3Violation.Frame.MalformedFrame(
            DecodeException(
                fieldPath = "Http3Frame.length",
                bufferPosition = position,
                expected = "0..${Int.MAX_VALUE}",
                actual = length.toString(),
            ),
        ),
    )
