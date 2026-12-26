@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.stream.append
import com.ditchoom.http.h3.webtransport.CapsuleParse
import com.ditchoom.http.h3.webtransport.ConnectRead
import com.ditchoom.http.h3.webtransport.WebTransportClose
import com.ditchoom.http.h3.webtransport.WebTransportCloseOf
import com.ditchoom.http.h3.webtransport.WebTransportSessionEnd
import com.ditchoom.http.h3.webtransport.WebTransportViolation
import com.ditchoom.http.h3.webtransport.WebTransportWire
import com.ditchoom.http.h3.webtransport.read
import com.ditchoom.io.Deadline
import com.ditchoom.quic.QuicFrameFailure
import com.ditchoom.quic.QuicReadSeam
import com.ditchoom.quic.QuicVarInt
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.getOrElse
import com.ditchoom.quic.read
import com.ditchoom.quic.readKeeping
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import kotlinx.coroutines.yield

/**
 * Reads a session's CONNECT stream after the 2xx: HTTP/3 frames, whose DATA payloads carry RFC 9297 capsules. A frame's
 * head is received on its own and its payload read in the pieces it arrives in, off the core stream itself, so a reset
 * answers the peer's code. Memory follows the capsules this side acts on, never a length the peer declares:
 * WT_CLOSE_SESSION is at most 1028 bytes of value, and every other capsule, and every unknown frame, is skipped as it
 * arrives. One coroutine reads; [release] returns what it holds.
 */
internal class ConnectStreamReader(
    private val receive: QuicReadSeam,
    private val pool: BufferPool,
    clock: Clock,
) {
    private val capsules = StreamProcessor.create(pool)
    private var frame: Framing = Framing.Header
    private var capsule: Capsuling = Capsuling.Header

    /** Bytes that arrived after the last DATA piece in the read that brought it: after a capsule this side acts on. */
    private var after = 0

    /**
     * What the session has nothing of: unknown frames, empty DATA, unknown capsules and repeated drains. A capsule this side knows and does not
     * use (a datagram, the flow-control ones) counts for the others' turn alone: a session may live on them.
     */
    private val ignored = IgnoredInput(clock)

    /** Reads until a capsule this side acts on, or the session's end. */
    suspend fun next(): ConnectRead {
        while (true) {
            when (val parsed = nextCapsule()) {
                Parsed.NeedMore -> after = 0
                is Parsed.Read -> return parsed.read
            }
            when (ignored.next()) {
                BeforeReading.Nothing -> Unit
                BeforeReading.OthersTurn -> yield()
                BeforeReading.GiveUp -> return violated(WebTransportViolation.Framing(onlyIgnored()))
            }
            when (val at = frame) {
                Framing.Header -> {
                    val head =
                        receive
                            .read(Http3FrameHead, Http3FrameHead, MAX_HEAD_BYTES.bytes, Deadline.UntilClosed) { it }
                            .getOrElse { return ended(it) }
                    when (val next = framingFor(head)) {
                        is Framed.Next -> {
                            frame = next.framing
                            if (next.framing is Framing.Data) ignored.discard(0) else ignored.ignore(0)
                        }
                        is Framed.Refused -> return violated(next.violation)
                    }
                }
                is Framing.Data, is Framing.Skip ->
                    receive.readKeeping(Deadline.UntilClosed) { lent -> payload(at, lent) }.getOrElse { return ended(it) }
            }
        }
    }

    /** Gives back every byte held. */
    fun release() = capsules.release()

    // A piece of the frame's payload from [lent]: DATA joins [capsules], an unknown frame's is skipped. What follows the
    // piece stays with the stream.
    private fun payload(
        at: Framing,
        lent: ReadBuffer,
    ) {
        when (at) {
            is Framing.Data -> {
                val piece = minOf(at.left, lent.remaining().toLong()).toInt()
                ignored.discard(piece)
                // What an unfinished capsule holds moves into the new buffer, so it stays in one: a pooled buffer is far larger
                // than a piece can be, and a peer chooses the pieces. At most a close capsule is held, so the move is small.
                val held = capsules.available()
                val copy = pool.allocate((held + piece).bytes)
                for (i in 0 until held) copy.writeByte(capsules.peekByte(i))
                capsules.skip(held)
                val limit = lent.limit()
                lent.setLimit(lent.position() + piece)
                copy.write(lent)
                lent.setLimit(limit)
                copy.resetForRead()
                capsules.append(copy)
                frame = if (piece.toLong() == at.left) Framing.Header else Framing.Data(at.left - piece, at.seen + piece)
            }
            is Framing.Skip -> {
                val piece = minOf(at.left, lent.remaining().toLong()).toInt()
                ignored.ignore(piece)
                lent.position(lent.position() + piece)
                frame = if (piece.toLong() == at.left) Framing.Header else Framing.Skip(at.left - piece, at.seen + piece)
            }
            Framing.Header -> Unit
        }
        after = lent.remaining()
    }

    private fun ended(why: ScopedRead.NoData): ConnectRead =
        when (why) {
            is ScopedRead.EndedShort -> ended(why.end)
            ScopedRead.End.PeerFinished -> finished()
            is ScopedRead.End.PeerReset -> ConnectRead.Over(WebTransportSessionEnd.AbortedByPeer(why.code))
            is ScopedRead.End.ConnectionEnded -> ConnectRead.Over(WebTransportSessionEnd.ConnectionEnded(why.end))
            is ScopedRead.Broken ->
                when (val failure = why.failure) {
                    // The peer's FIN inside a frame's head.
                    is QuicFrameFailure.Truncated ->
                        violated(WebTransportViolation.Framing(Http3Violation.Frame.FrameTruncatedAtEnd(failure.heldBytes)))
                    is QuicFrameFailure.Oversized, is QuicFrameFailure.Unsized, is QuicFrameFailure.Rejected, QuicFrameFailure.Unframed,
                    is QuicFrameFailure.BoundOutOfRange,
                    ->
                        violated(WebTransportViolation.Framing(Http3Violation.Frame.MalformedFrame()))
                }
            // A read under Deadline.UntilClosed never passes its deadline; were one to, the stream's framing is broken.
            ScopedRead.DeadlinePassed -> violated(WebTransportViolation.Framing(Http3Violation.Frame.MalformedFrame()))
        }

    // The peer's FIN: clean between capsules; inside a frame or a capsule, the stream was cut short.
    private fun finished(): ConnectRead {
        val inFrame =
            when (val at = frame) {
                Framing.Header -> 0L
                is Framing.Data -> at.seen
                is Framing.Skip -> at.seen
            }
        if (inFrame > 0) {
            val seen = inFrame.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return violated(WebTransportViolation.Framing(Http3Violation.Frame.FrameTruncatedAtEnd(seen.bytes)))
        }
        val inCapsule =
            when (val at = capsule) {
                Capsuling.Header -> capsules.available().toLong()
                is Capsuling.Skip -> at.seen
            }
        if (inCapsule > 0) return violated(WebTransportViolation.CapsuleTruncated(inCapsule.bytes))
        return ConnectRead.Over(WebTransportSessionEnd.ByPeer(WebTransportClose.Clean))
    }

    // What follows a frame header of [type] and [length]: DATA carries capsules; a frame HTTP/3 defines has no place
    // here; an unknown one is skipped (RFC 9114 §9), except an HTTP/2 type, and WT_STREAM, which only opens a stream.
    private fun framingFor(head: Http3FrameHeadValue): Framed {
        val type = head.type
        val length = head.length.inWholeBytes
        val headerBytes = head.headerBytes.inWholeBytes
        return when {
            type == Http3FrameType.DATA ->
                Framed.Next(if (length == 0L) Framing.Header else Framing.Data(length, headerBytes))
            type in DEFINED_ELSEWHERE || type == WebTransportWire.WT_BIDI_STREAM_SIGNAL ->
                Framed.Refused(WebTransportViolation.FrameOnConnectStream(type))
            Http3FrameType.isReservedHttp2(type) ->
                Framed.Refused(WebTransportViolation.Framing(Http3Violation.Placement.ReservedHttp2Frame(type)))
            else -> Framed.Next(if (length == 0L) Framing.Header else Framing.Skip(length, headerBytes))
        }
    }

    // The next capsule this side acts on, skipping the rest as their bytes arrive.
    private fun nextCapsule(): Parsed {
        while (true) {
            when (val at = capsule) {
                is Capsuling.Skip -> {
                    val piece = minOf(at.left, capsules.available().toLong()).toInt()
                    capsules.skip(piece)
                    if (piece > 0 && at.what != Skipped.Known) ignored.ignore(piece)
                    if (piece.toLong() < at.left) {
                        capsule = Capsuling.Skip(at.left - piece, at.seen + piece, at.what)
                        return Parsed.NeedMore
                    }
                    capsule = Capsuling.Header
                    when (at.what) {
                        Skipped.Drain -> return Parsed.Read(ConnectRead.Drain)
                        Skipped.Known, Skipped.Unknown -> Unit
                    }
                }
                Capsuling.Header -> {
                    val type = capsuleVarIntAt(0)
                    if (type == QuicVarInt.NEEDS_MORE) return Parsed.NeedMore
                    val typeBytes = QuicVarInt.lengthFromFirstByte(capsules.peekByte(0).toInt())
                    val length = capsuleVarIntAt(typeBytes)
                    if (length == QuicVarInt.NEEDS_MORE) return Parsed.NeedMore
                    val header = typeBytes + QuicVarInt.lengthFromFirstByte(capsules.peekByte(typeBytes).toInt())
                    if (type == WebTransportWire.WT_CLOSE_SESSION) return closeCapsule(length, header)
                    if (WebTransportWire.isProhibitedCapsule(
                            type,
                        )
                    ) {
                        return Parsed.Read(violated(WebTransportViolation.ProhibitedCapsule(type)))
                    }
                    if (type == WebTransportWire.WT_DRAIN_SESSION && length != 0L) {
                        return Parsed.Read(violated(WebTransportViolation.DrainNotEmpty(length.bytes)))
                    }
                    capsules.skip(header)
                    val what =
                        when {
                            type == WebTransportWire.WT_DRAIN_SESSION -> Skipped.Drain
                            type == WebTransportWire.DATAGRAM_CAPSULE || WebTransportWire.isFlowControlCapsule(type) -> Skipped.Known
                            else -> Skipped.Unknown
                        }
                    if (what != Skipped.Known) ignored.ignore(0)
                    capsule = Capsuling.Skip(length, header.toLong(), what)
                }
            }
        }
    }

    private fun closeCapsule(
        length: Long,
        header: Int,
    ): Parsed {
        if (length < CLOSE_CODE_BYTES) return Parsed.Read(violated(WebTransportViolation.CloseTooShort(length.bytes)))
        val reasonBytes = length - CLOSE_CODE_BYTES
        if (reasonBytes > WebTransportWire.MAX_CLOSE_REASON_BYTES) {
            return Parsed.Read(violated(WebTransportViolation.ReasonTooLong(reasonBytes.bytes)))
        }
        if (capsules.available() < header + length) return Parsed.NeedMore
        val info =
            try {
                (WebTransportWire.nextCapsule(capsules) as CapsuleParse.Close).info
            } catch (notUtf8: Http3StreamException) {
                return Parsed.Read(violated(WebTransportViolation.ReasonNotUtf8))
            }
        // What arrived after the capsule, of the bytes read so far; the owner stops reading once the session has ended.
        if (capsules.available() > 0 || after > 0 || frame != Framing.Header) {
            return Parsed.Read(violated(WebTransportViolation.BytesAfterClose))
        }
        val close = (WebTransportClose.of(info.code.toUInt(), info.reason) as WebTransportCloseOf.Made).close
        return Parsed.Read(ConnectRead.Over(WebTransportSessionEnd.ByPeer(close)))
    }

    private fun violated(violation: WebTransportViolation): ConnectRead = ConnectRead.Over(WebTransportSessionEnd.PeerViolated(violation))

    // The varint at [offset] in [capsules], or NEEDS_MORE when it is not whole there.
    private fun capsuleVarIntAt(offset: Int): Long = QuicVarInt.peek(offset, capsules.available()) { capsules.peekByte(it).toInt() }

    /** Where the frame walk is: at a header, inside a DATA payload, or inside a frame being skipped. */
    private sealed interface Framing {
        data object Header : Framing

        /** [left] payload bytes to come; [seen] of the frame read. */
        class Data(
            val left: Long,
            val seen: Long,
        ) : Framing

        class Skip(
            val left: Long,
            val seen: Long,
        ) : Framing
    }

    private sealed interface Framed {
        class Next(
            val framing: Framing,
        ) : Framed

        class Refused(
            val violation: WebTransportViolation,
        ) : Framed
    }

    /** Where the capsule walk is: at a header, or inside a capsule being skipped, which is [what]. */
    private sealed interface Capsuling {
        data object Header : Capsuling

        class Skip(
            val left: Long,
            val seen: Long,
            val what: Skipped,
        ) : Capsuling
    }

    /** What a skipped capsule is. */
    private enum class Skipped {
        /** WT_DRAIN_SESSION: reported once it is whole. */
        Drain,

        /** One this side knows and does not use. */
        Known,

        Unknown,
    }

    private sealed interface Parsed {
        data object NeedMore : Parsed

        class Read(
            val read: ConnectRead,
        ) : Parsed
    }

    private companion object {
        const val CLOSE_CODE_BYTES = 4L

        /** A frame head: two QUIC varints of at most eight bytes each. */
        const val MAX_HEAD_BYTES = 16

        /** Frame types HTTP/3 defines that a request stream never carries once its head is read. */
        val DEFINED_ELSEWHERE =
            setOf(Http3FrameType.HEADERS, Http3FrameType.CANCEL_PUSH, Http3FrameType.SETTINGS) +
                setOf(Http3FrameType.PUSH_PROMISE, Http3FrameType.GOAWAY, Http3FrameType.MAX_PUSH_ID)
    }
}
