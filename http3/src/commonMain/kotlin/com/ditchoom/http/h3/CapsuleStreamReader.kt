@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.stream.StreamProcessor
import com.ditchoom.buffer.stream.append
import com.ditchoom.io.Deadline
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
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

/** How a CONNECT stream that carries capsules (RFC 9297 section 3) stopped being read. */
internal sealed interface CapsuleStreamEnd {
    /** The peer's FIN, between two capsules. */
    data object Finished : CapsuleStreamEnd

    /** The peer reset the stream with [code]. */
    class Reset(
        val code: QuicAppErrorCode,
    ) : CapsuleStreamEnd

    /** The connection ended, as [end] says. */
    class ConnectionEnded(
        val end: QuicConnectionEnd,
    ) : CapsuleStreamEnd

    /** The peer's FIN came [bytes] into a capsule. */
    class CapsuleCut(
        val bytes: ByteCount,
    ) : CapsuleStreamEnd

    /** A frame of [wireType], which HTTP/3 defines and a CONNECT stream does not carry after its head (RFC 9114 section 4.4). */
    class FrameOutOfPlace(
        val wireType: Long,
    ) : CapsuleStreamEnd

    /** The stream's framing broke HTTP/3's rules, as [violation] says. */
    class Framing(
        val violation: Http3Violation,
    ) : CapsuleStreamEnd
}

/** What becomes of a capsule. */
internal sealed interface CapsuleTurn<out R> {
    /** Skipped as its bytes arrive, whatever its length: one the reader has nothing of. */
    data object SkipUnknown : CapsuleTurn<Nothing>

    /** Skipped as its bytes arrive: one the reader knows and has no use for. A peer may send any amount of it. */
    data object SkipKnown : CapsuleTurn<Nothing>

    /** Skipped, and once it is whole the read answers [read]. */
    class SkipThenAnswer<R>(
        val read: R,
    ) : CapsuleTurn<R>

    /** Held until it is whole, then given to [CapsuleRules.whole]: its rules bound its length before they answer this. */
    data object Hold : CapsuleTurn<Nothing>

    /** The read answers [read] at once. */
    class Answer<R>(
        val read: R,
    ) : CapsuleTurn<R>
}

/** What a held capsule came to. */
internal sealed interface CapsuleTaken<out R> {
    /** It was taken: the reader goes on. */
    data object GoOn : CapsuleTaken<Nothing>

    /** The read answers [read]. */
    class Answer<R>(
        val read: R,
    ) : CapsuleTaken<R>
}

/** Whether bytes of the stream had arrived behind a capsule when it was whole. */
internal enum class BehindCapsule { Nothing, Bytes }

/** What one protocol of capsules makes of what [CapsuleStreamReader] finds: the walk is the reader's, the meaning is here. */
internal interface CapsuleRules<R : Any> {
    /** Whether a frame of [type], which RFC 9114 does not define, has no place on this stream either; any other is skipped (section 9). */
    fun refusesFrame(type: Long): Boolean

    /** What becomes of the capsule of [type] that begins, [length] bytes of value to come. */
    fun begins(
        type: Long,
        length: Long,
    ): CapsuleTurn<R>

    /** The held capsule of [type] is whole: [capsules] stands at its first header byte, [header] bytes before its [length] of value. Takes all of it. */
    fun whole(
        type: Long,
        capsules: StreamProcessor,
        header: Int,
        length: Int,
        behind: BehindCapsule,
    ): CapsuleTaken<R>

    /** The stream is over, as [end] says. */
    fun over(end: CapsuleStreamEnd): R
}

/**
 * Reads a CONNECT stream after its 2xx: HTTP/3 frames, whose DATA payloads carry RFC 9297 capsules, for the protocol [rules] speak. A
 * frame's head is received on its own and its payload read in the pieces it arrives in, off the core stream itself, so a reset
 * answers the peer's code. Memory follows the capsules the rules hold, never a length the peer declares: every other capsule, and every
 * unknown frame, is skipped as it arrives. One coroutine reads; [release] returns what it holds.
 */
internal class CapsuleStreamReader<R : Any>(
    private val receive: QuicReadSeam,
    private val pool: BufferPool,
    clock: Clock,
    private val rules: CapsuleRules<R>,
) {
    private val capsules = StreamProcessor.create(pool)
    private var frame: Framing = Framing.Header
    private var capsule: Capsuling<R> = Capsuling.Header

    /** Bytes that arrived after the last DATA piece in the read that brought it. */
    private var after = 0

    /**
     * What the protocol has nothing of: unknown frames, empty DATA, unknown capsules and those skipped with an answer. A capsule it knows, held or
     * not, counts for the others' turn alone: a peer may live on them.
     */
    private val ignored = IgnoredInput(clock)

    /** Reads until [rules] have an answer: a capsule's, or the stream's end. */
    suspend fun next(): R {
        while (true) {
            when (val parsed = nextCapsule()) {
                Parsed.NeedMore -> after = 0
                is Parsed.Answer -> return parsed.read
            }
            when (ignored.next()) {
                BeforeReading.Nothing -> Unit
                BeforeReading.OthersTurn -> yield()
                BeforeReading.GiveUp -> return rules.over(CapsuleStreamEnd.Framing(onlyIgnored()))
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
                        is Framed.Refused -> return rules.over(next.end)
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
                // than a piece can be, and a peer chooses the pieces. The rules hold small capsules only, so the move is small.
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

    private fun ended(why: ScopedRead.NoData): R =
        when (why) {
            is ScopedRead.EndedShort -> ended(why.end)
            ScopedRead.End.PeerFinished -> rules.over(finished())
            is ScopedRead.End.PeerReset -> rules.over(CapsuleStreamEnd.Reset(why.code))
            is ScopedRead.End.ConnectionEnded -> rules.over(CapsuleStreamEnd.ConnectionEnded(why.end))
            is ScopedRead.Broken ->
                when (val failure = why.failure) {
                    // The peer's FIN inside a frame's head.
                    is QuicFrameFailure.Truncated -> framing(Http3Violation.Frame.FrameTruncatedAtEnd(failure.heldBytes))
                    is QuicFrameFailure.Oversized, is QuicFrameFailure.Unsized, is QuicFrameFailure.Rejected, QuicFrameFailure.Unframed,
                    is QuicFrameFailure.BoundOutOfRange,
                    -> framing(Http3Violation.Frame.MalformedFrame())
                }
            // A read under Deadline.UntilClosed never passes its deadline; were one to, the stream's framing is broken.
            ScopedRead.DeadlinePassed -> framing(Http3Violation.Frame.MalformedFrame())
        }

    private fun framing(violation: Http3Violation): R = rules.over(CapsuleStreamEnd.Framing(violation))

    // The peer's FIN: clean between capsules; inside a frame or a capsule, the stream was cut short.
    private fun finished(): CapsuleStreamEnd {
        val inFrame =
            when (val at = frame) {
                Framing.Header -> 0L
                is Framing.Data -> at.seen
                is Framing.Skip -> at.seen
            }
        if (inFrame > 0) {
            val seen = inFrame.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            return CapsuleStreamEnd.Framing(Http3Violation.Frame.FrameTruncatedAtEnd(seen.bytes))
        }
        val inCapsule =
            when (val at = capsule) {
                Capsuling.Header -> capsules.available().toLong()
                is Capsuling.Skip -> at.seen
            }
        return if (inCapsule > 0) CapsuleStreamEnd.CapsuleCut(inCapsule.bytes) else CapsuleStreamEnd.Finished
    }

    // What follows a frame header of [type] and [length]: DATA carries capsules; a frame HTTP/3 defines has no place
    // here; an unknown one is skipped (RFC 9114 §9), except an HTTP/2 type and what the rules refuse.
    private fun framingFor(head: Http3FrameHeadValue): Framed {
        val type = head.type
        val length = head.length.inWholeBytes
        val headerBytes = head.headerBytes.inWholeBytes
        return when {
            type == Http3FrameType.DATA ->
                Framed.Next(if (length == 0L) Framing.Header else Framing.Data(length, headerBytes))
            type in DEFINED_ELSEWHERE || rules.refusesFrame(type) ->
                Framed.Refused(CapsuleStreamEnd.FrameOutOfPlace(type))
            Http3FrameType.isReservedHttp2(type) ->
                Framed.Refused(CapsuleStreamEnd.Framing(Http3Violation.Placement.ReservedHttp2Frame(type)))
            else -> Framed.Next(if (length == 0L) Framing.Header else Framing.Skip(length, headerBytes))
        }
    }

    // The next capsule the rules answer, skipping the rest as their bytes arrive.
    private fun nextCapsule(): Parsed<R> {
        while (true) {
            when (val at = capsule) {
                is Capsuling.Skip -> {
                    val piece = minOf(at.left, capsules.available().toLong()).toInt()
                    capsules.skip(piece)
                    if (piece > 0 && at.turn !is CapsuleTurn.SkipKnown) ignored.ignore(piece)
                    if (piece.toLong() < at.left) {
                        capsule = Capsuling.Skip(at.left - piece, at.seen + piece, at.turn)
                        return Parsed.NeedMore
                    }
                    capsule = Capsuling.Header
                    val turn = at.turn
                    if (turn is CapsuleTurn.SkipThenAnswer) return Parsed.Answer(turn.read)
                }
                Capsuling.Header -> {
                    val type = capsuleVarIntAt(0)
                    if (type == QuicVarInt.NEEDS_MORE) return Parsed.NeedMore
                    val typeBytes = QuicVarInt.lengthFromFirstByte(capsules.peekByte(0).toInt())
                    val length = capsuleVarIntAt(typeBytes)
                    if (length == QuicVarInt.NEEDS_MORE) return Parsed.NeedMore
                    val header = typeBytes + QuicVarInt.lengthFromFirstByte(capsules.peekByte(typeBytes).toInt())
                    when (val turn = rules.begins(type, length)) {
                        is CapsuleTurn.Answer -> return Parsed.Answer(turn.read)
                        CapsuleTurn.Hold -> {
                            if (capsules.available() < header + length) return Parsed.NeedMore
                            val behind =
                                if (capsules.available() > header + length || after > 0 || frame != Framing.Header) {
                                    BehindCapsule.Bytes
                                } else {
                                    BehindCapsule.Nothing
                                }
                            when (val taken = rules.whole(type, capsules, header, length.toInt(), behind)) {
                                CapsuleTaken.GoOn -> Unit
                                is CapsuleTaken.Answer -> return Parsed.Answer(taken.read)
                            }
                        }
                        CapsuleTurn.SkipKnown, CapsuleTurn.SkipUnknown, is CapsuleTurn.SkipThenAnswer -> {
                            capsules.skip(header)
                            if (turn !is CapsuleTurn.SkipKnown) ignored.ignore(0)
                            capsule = Capsuling.Skip(length, header.toLong(), turn)
                        }
                    }
                }
            }
        }
    }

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
            val end: CapsuleStreamEnd,
        ) : Framed
    }

    /** Where the capsule walk is: at a header, or inside a capsule being skipped, as [Skip.turn] says. */
    private sealed interface Capsuling<out R> {
        data object Header : Capsuling<Nothing>

        class Skip<R>(
            val left: Long,
            val seen: Long,
            val turn: CapsuleTurn<R>,
        ) : Capsuling<R>
    }

    private sealed interface Parsed<out R> {
        data object NeedMore : Parsed<Nothing>

        class Answer<R>(
            val read: R,
        ) : Parsed<R>
    }

    private companion object {
        /** A frame head: two QUIC varints of at most eight bytes each. */
        const val MAX_HEAD_BYTES = 16

        /** Frame types HTTP/3 defines that a request stream never carries once its head is read. */
        val DEFINED_ELSEWHERE =
            setOf(Http3FrameType.HEADERS, Http3FrameType.CANCEL_PUSH, Http3FrameType.SETTINGS) +
                setOf(Http3FrameType.PUSH_PROMISE, Http3FrameType.GOAWAY, Http3FrameType.MAX_PUSH_ID)
    }
}
