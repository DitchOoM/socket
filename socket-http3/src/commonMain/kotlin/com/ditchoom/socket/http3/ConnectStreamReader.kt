package com.ditchoom.socket.http3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.socket.http3.codec.CapsuleParse
import com.ditchoom.socket.http3.codec.Http3FrameType
import com.ditchoom.socket.http3.codec.Http3StreamException
import com.ditchoom.socket.http3.codec.Http3Violation
import com.ditchoom.socket.http3.codec.VarIntCodec
import com.ditchoom.socket.http3.codec.WebTransportWire
import com.ditchoom.socket.quic.QuicReceiveStream
import com.ditchoom.socket.quic.ReadAtLeast
import com.ditchoom.socket.quic.ScopedRead

/**
 * Reads a session's CONNECT stream after the 2xx: HTTP/3 frames, whose DATA payloads carry RFC 9297 capsules. Reads
 * the core stream itself, so a reset answers the peer's code. Memory follows the capsules this side acts on, never a
 * length the peer declares: WT_CLOSE_SESSION is at most 1028 bytes of value, and every other capsule, and every unknown
 * frame, is skipped as it arrives. One coroutine reads; [release] returns what it holds.
 */
internal class ConnectStreamReader(
    private val receive: QuicReceiveStream,
    private val pool: BufferPool,
) {
    private val capsules = StreamProcessor.create(pool)
    private var frame: Framing = Framing.Header
    private var capsule: Capsuling = Capsuling.Header

    /** Bytes lent and handed back unread: after a capsule this side acts on, or a header not yet whole. */
    private var kept = 0

    /** What the next read must lend: more than a partial header kept, or anything. */
    private var nextRead: ReadAtLeast = ReadAtLeast.Any

    /** Reads until a capsule this side acts on, or the session's end. */
    suspend fun next(): ConnectRead {
        while (true) {
            when (val parsed = nextCapsule()) {
                Parsed.NeedMore -> Unit
                is Parsed.Read -> return parsed.read
            }
            val lent = receive.readNextKeeping(ReadPolicy.UntilClosed, nextRead)
            if (lent !is ReadBuffer) return ended(lent as ScopedRead.NoData)
            when (val framed = frames(lent)) {
                Parsed.NeedMore -> Unit
                is Parsed.Read -> return framed.read
            }
        }
    }

    /** Gives back every byte held. */
    fun release() = capsules.release()

    private fun ended(why: ScopedRead.NoData): ConnectRead =
        when (why) {
            ScopedRead.End.PeerFinished -> finished()
            is ScopedRead.End.PeerReset -> ConnectRead.Over(WebTransportSessionEnd.AbortedByPeer(why.code))
            is ScopedRead.End.ConnectionEnded -> ConnectRead.Over(WebTransportSessionEnd.ConnectionEnded(why.end))
            // Neither answers a plain read under ReadPolicy.UntilClosed; were one to, the stream's framing is broken.
            ScopedRead.DeadlinePassed, is ScopedRead.Broken -> violated(WebTransportViolation.Framing(Http3Violation.MalformedFrame()))
        }

    // The peer's FIN: clean between capsules; inside a frame or a capsule, the stream was cut short.
    private fun finished(): ConnectRead {
        val inFrame =
            when (val at = frame) {
                Framing.Header -> kept.toLong()
                is Framing.Data -> at.seen
                is Framing.Skip -> at.seen
            }
        if (inFrame > 0) {
            val seen = inFrame.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return violated(WebTransportViolation.Framing(Http3Violation.FrameTruncatedAtEnd(seen)))
        }
        val inCapsule =
            when (val at = capsule) {
                Capsuling.Header -> capsules.available().toLong()
                is Capsuling.Skip -> at.seen
            }
        if (inCapsule > 0) return violated(WebTransportViolation.CapsuleTruncated(inCapsule))
        return ConnectRead.Over(WebTransportSessionEnd.ByPeer(WebTransportClose.Clean))
    }

    // Walks the frames in [lent]: DATA payloads join [capsules], unknown frames are skipped, a partial header is kept.
    // A capsule this side acts on stops the walk, the rest kept for the next read, so what follows it is seen in order.
    private fun frames(lent: ReadBuffer): Parsed {
        kept = 0
        nextRead = ReadAtLeast.Any
        while (lent.remaining() > 0) {
            when (val at = frame) {
                Framing.Header -> {
                    val start = lent.position()
                    val headerBytes = headerLength(lent)
                    if (headerBytes == 0) {
                        kept = lent.remaining()
                        nextRead = ReadAtLeast.moreThan(kept)
                        break
                    }
                    val type = VarIntCodec.decode(lent, DecodeContext.Empty)
                    val length = VarIntCodec.decode(lent, DecodeContext.Empty)
                    when (val next = framingFor(type, length, (lent.position() - start).toLong())) {
                        is Framed.Next -> frame = next.framing
                        is Framed.Refused -> {
                            receive.readKept(lent)
                            return Parsed.Read(violated(next.violation))
                        }
                    }
                }
                is Framing.Data -> {
                    val piece = minOf(at.left, lent.remaining().toLong()).toInt()
                    val copy = pool.allocate(piece)
                    val limit = lent.limit()
                    lent.setLimit(lent.position() + piece)
                    copy.write(lent)
                    lent.setLimit(limit)
                    copy.resetForRead()
                    capsules.append(copy)
                    frame = if (piece.toLong() == at.left) Framing.Header else Framing.Data(at.left - piece, at.seen + piece)
                    kept = lent.remaining()
                    when (val parsed = nextCapsule()) {
                        Parsed.NeedMore -> kept = 0
                        is Parsed.Read -> {
                            receive.readKept(lent)
                            return parsed
                        }
                    }
                }
                is Framing.Skip -> {
                    val piece = minOf(at.left, lent.remaining().toLong()).toInt()
                    lent.position(lent.position() + piece)
                    frame = if (piece.toLong() == at.left) Framing.Header else Framing.Skip(at.left - piece, at.seen + piece)
                }
            }
        }
        receive.readKept(lent)
        return Parsed.NeedMore
    }

    // What follows a frame header of [type] and [length]: DATA carries capsules; a frame HTTP/3 defines has no place
    // here; an unknown one is skipped (RFC 9114 §9), except an HTTP/2 type, and WT_STREAM, which only opens a stream.
    private fun framingFor(
        type: Long,
        length: Long,
        headerBytes: Long,
    ): Framed =
        when {
            type == Http3FrameType.DATA ->
                Framed.Next(if (length == 0L) Framing.Header else Framing.Data(length, headerBytes))
            type in DEFINED_ELSEWHERE || type == WebTransportWire.WT_BIDI_STREAM_SIGNAL ->
                Framed.Refused(WebTransportViolation.FrameOnConnectStream(type))
            Http3FrameType.isReservedHttp2(type) ->
                Framed.Refused(WebTransportViolation.Framing(Http3Violation.ReservedHttp2Frame(type)))
            else -> Framed.Next(if (length == 0L) Framing.Header else Framing.Skip(length, headerBytes))
        }

    // The next capsule this side acts on, skipping the rest as their bytes arrive.
    private fun nextCapsule(): Parsed {
        while (true) {
            when (val at = capsule) {
                is Capsuling.Skip -> {
                    val piece = minOf(at.left, capsules.available().toLong()).toInt()
                    capsules.skip(piece)
                    if (piece.toLong() < at.left) {
                        capsule = Capsuling.Skip(at.left - piece, at.seen + piece, at.then)
                        return Parsed.NeedMore
                    }
                    capsule = Capsuling.Header
                    when (at.then) {
                        AfterSkip.Drain -> return Parsed.Read(ConnectRead.Drain)
                        AfterSkip.Nothing -> Unit
                    }
                }
                Capsuling.Header -> {
                    val typeBytes = varIntBytesAt(0)
                    if (typeBytes == 0) return Parsed.NeedMore
                    val lengthBytes = varIntBytesAt(typeBytes)
                    if (lengthBytes == 0) return Parsed.NeedMore
                    val type = varIntAt(0, typeBytes)
                    val length = varIntAt(typeBytes, lengthBytes)
                    val header = typeBytes + lengthBytes
                    if (type == WebTransportWire.WT_CLOSE_SESSION) return closeCapsule(length, header)
                    capsules.skip(header)
                    val then = if (type == WebTransportWire.WT_DRAIN_SESSION) AfterSkip.Drain else AfterSkip.Nothing
                    capsule = Capsuling.Skip(length, header.toLong(), then)
                }
            }
        }
    }

    private fun closeCapsule(
        length: Long,
        header: Int,
    ): Parsed {
        if (length < CLOSE_CODE_BYTES) return Parsed.Read(violated(WebTransportViolation.CloseTooShort(length)))
        val reasonBytes = length - CLOSE_CODE_BYTES
        if (reasonBytes > WebTransportWire.MAX_CLOSE_REASON_BYTES) {
            return Parsed.Read(violated(WebTransportViolation.ReasonTooLong(reasonBytes)))
        }
        if (capsules.available() < header + length) return Parsed.NeedMore
        val info =
            try {
                (WebTransportWire.nextCapsule(capsules) as CapsuleParse.Close).info
            } catch (notUtf8: Http3StreamException) {
                return Parsed.Read(violated(WebTransportViolation.ReasonNotUtf8))
            }
        // What arrived after the capsule, of the bytes read so far; the owner stops reading once the session has ended.
        if (capsules.available() > 0 || kept > 0 || frame != Framing.Header) {
            return Parsed.Read(violated(WebTransportViolation.BytesAfterClose))
        }
        val close = (WebTransportClose.of(info.code.toUInt(), info.reason) as WebTransportCloseOf.Made).close
        return Parsed.Read(ConnectRead.Over(WebTransportSessionEnd.ByPeer(close)))
    }

    private fun violated(violation: WebTransportViolation): ConnectRead = ConnectRead.Over(WebTransportSessionEnd.PeerViolated(violation))

    // The bytes of the varint at [offset] in [capsules], or 0 when it is not whole there.
    private fun varIntBytesAt(offset: Int): Int {
        if (capsules.available() <= offset) return 0
        val bytes = VarIntCodec.lengthFromPrefix(capsules.peekByte(offset).toInt() and 0xFF)
        return if (capsules.available() >= offset + bytes) bytes else 0
    }

    private fun varIntAt(
        offset: Int,
        bytes: Int,
    ): Long {
        var value = (capsules.peekByte(offset).toLong() and 0x3F)
        for (i in 1 until bytes) value = (value shl 8) or (capsules.peekByte(offset + i).toLong() and 0xFF)
        return value
    }

    // The length of the whole frame header at [lent]'s position, or 0 when it is not whole there.
    private fun headerLength(lent: ReadBuffer): Int {
        val start = lent.position()
        val typeBytes = VarIntCodec.lengthFromPrefix(lent[start].toInt() and 0xFF)
        if (lent.remaining() <= typeBytes) return 0
        val header = typeBytes + VarIntCodec.lengthFromPrefix(lent[start + typeBytes].toInt() and 0xFF)
        return if (lent.remaining() >= header) header else 0
    }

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

    /** Where the capsule walk is: at a header, or inside a capsule being skipped, [then] to be reported. */
    private sealed interface Capsuling {
        data object Header : Capsuling

        class Skip(
            val left: Long,
            val seen: Long,
            val then: AfterSkip,
        ) : Capsuling
    }

    private enum class AfterSkip { Drain, Nothing }

    private sealed interface Parsed {
        data object NeedMore : Parsed

        class Read(
            val read: ConnectRead,
        ) : Parsed
    }

    private companion object {
        const val CLOSE_CODE_BYTES = 4L

        /** Frame types HTTP/3 defines that a request stream never carries once its head is read. */
        val DEFINED_ELSEWHERE =
            setOf(Http3FrameType.HEADERS, Http3FrameType.CANCEL_PUSH, Http3FrameType.SETTINGS) +
                setOf(Http3FrameType.PUSH_PROMISE, Http3FrameType.GOAWAY, Http3FrameType.MAX_PUSH_ID)
    }
}
