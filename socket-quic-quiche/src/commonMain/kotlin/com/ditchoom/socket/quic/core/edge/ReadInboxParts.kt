package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.ReadAtLeast
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.OpId
import com.ditchoom.socket.quic.core.observe.OpKind
import com.ditchoom.socket.quic.core.observe.OpMark
import com.ditchoom.socket.quic.core.stream.Side
import com.ditchoom.socket.quic.core.stream.StreamTable
import kotlinx.coroutines.CancellableContinuation
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/** What a read of a [ReadInbox] is answered. */
internal sealed interface ReadNext {
    /** The stream's buffer, lent until the read's block returns; one per stream, made once. */
    class Lent(
        private val from: LentBytes,
    ) : ReadNext {
        /** The read's own, from its answer until its block returns. */
        val bytes: ReadBuffer get() = from.lent()
    }

    /** After the connection's end: bytes it held for the stream, the caller's to free once its block returns. */
    class Held(
        val bytes: PlatformBuffer,
    ) : ReadNext

    /** The stream gives no more. */
    class Ended(
        val end: ScopedRead.End,
    ) : ReadNext

    /** The stream gives no more, and keeps fewer bytes than the read needs in one piece: they stay kept. */
    class Unmet(
        val end: ScopedRead.End,
    ) : ReadNext

    data object DeadlinePassed : ReadNext

    /** The stream reads no more: it was stopped, or a receiver took it. */
    data object Closed : ReadNext

    /** Another read of the stream is still out: a stream has one reader at a time. */
    data object Busy : ReadNext

    /** quiche refused the read, or the read's own attempt threw. */
    class Refused(
        val failure: Raised,
    ) : ReadNext
}

/** What becomes of the bytes a read's block leaves unread. */
internal enum class Unread { Dropped, Kept }

/** Whether a receiver took a stream's reads over, or a read's block still has its bytes. */
internal enum class Pass { Passed, InRead }

/**
 * What a read waits for, in one word: [need] bytes in one piece in the low bits, at most [ReadAtLeast.MAX_BYTES] for a
 * read of bytes and [FRAME_MAX_BYTES] for a frame, and what becomes of the bytes its block leaves ([unread]) above them.
 */
@JvmInline
internal value class ReadWant private constructor(
    private val word: Int,
) {
    val need: Int get() = word and NEED_MASK

    val unread: Unread get() = Unread.entries[word ushr UNREAD_SHIFT]

    companion object {
        private const val UNREAD_SHIFT = 24
        private const val NEED_MASK = (1 shl UNREAD_SHIFT) - 1

        /** The most bytes a frame is held in one piece for. */
        const val FRAME_MAX_BYTES = NEED_MASK

        fun of(
            atLeast: ReadAtLeast,
            unread: Unread,
        ): ReadWant = ReadWant((unread.ordinal shl UNREAD_SHIFT) or atLeast.bytes)

        /** A receive's read: [need] bytes of a frame in one piece, from one to [FRAME_MAX_BYTES], what is left kept. */
        fun frame(need: Int): ReadWant = ReadWant((Unread.Kept.ordinal shl UNREAD_SHIFT) or need.coerceIn(1, FRAME_MAX_BYTES))
    }
}

/** Who has a [ReadInbox]'s buffer, and whether a read waits. */
internal sealed interface ReadHold {
    /** The loop has it; no read waits. */
    data object Idle : ReadHold

    /** The loop has it; [caller] waits for what it [want]s, at most [bound], as the read [id]. */
    class Waiting(
        val caller: CancellableContinuation<ReadNext>,
        val bound: Duration,
        private val id: OpId,
        val want: ReadWant,
    ) : ReadHold {
        /** The read's mark, made where a stage is written. */
        val mark: OpMark get() = id.of(OpKind.ScopedRead)
    }

    /** A read's block has it. */
    data object Lent : ReadHold

    /** A keeping read's block has it, and the stream gave its end: its return calls the loop, which frees it once nothing is kept. */
    data object LentLast : ReadHold

    /** A block has it, and the connection ended: the block's return keeps what it left for the next read, or frees it. */
    data object EndedLent : ReadHold

    /** The connection ended and nobody has it; it keeps bytes, which the next read is lent before what the end holds. */
    data object EndedKept : ReadHold

    /** A receiver took the stream: the loop moves what is kept to it and frees the buffer. */
    data object Passing : ReadHold

    /** The stream let it go; the loop frees it. */
    data object Leaving : ReadHold

    /** The stream let it go while a block had it; the block's return hands it to the loop to free. */
    data object LeavingLent : ReadHold

    /** Freed: the connection ended or the stream let go. Reads take what the end held. */
    data object Left : ReadHold

    /** A read's block has it, and the stream gave its end: the block's return frees it, and it is [spent]. */
    class SpentLent(
        val spent: Spent,
    ) : ReadHold

    /** Freed: the stream gave its end, which every read after answers. */
    class Spent(
        val answer: ReadNext,
    ) : ReadHold
}

/** What became of a buffer nobody has after the connection's end; [Moved] when another thread moved it first. */
internal enum class AtEnd { Kept, Freed, Moved }

/** Whether a read came back with its answer, or its caller was cancelled out of the wait. */
internal enum class ReadReturn { Answered, Cancelled }

/** Inside: whether the loop met the stream's end, and how it answers reads. */
internal sealed interface ReadEnd {
    data object Open : ReadEnd

    /** The end's states of the buffer, made with it, so a stream ending allocates nothing more. */
    class Ended(
        val answer: ReadNext,
    ) : ReadEnd {
        val spent = ReadHold.Spent(answer)
        val spentLent = ReadHold.SpentLent(spent)

        /** What a read that needs more bytes than are kept is answered. */
        val unmet: ReadNext =
            when (answer) {
                is ReadNext.Ended -> ReadNext.Unmet(answer.end)
                is ReadNext.Lent, is ReadNext.Held, is ReadNext.Unmet, is ReadNext.DeadlinePassed, is ReadNext.Closed,
                is ReadNext.Busy, is ReadNext.Refused,
                -> answer
            }
    }
}

/** A held buffer that a cancelled caller never took is freed. */
internal fun ReadNext.freeUntaken() =
    when (this) {
        is ReadNext.Held -> bytes.freeIfNeeded()
        is ReadNext.Lent, is ReadNext.Ended, is ReadNext.Unmet, is ReadNext.DeadlinePassed, is ReadNext.Closed,
        is ReadNext.Busy, is ReadNext.Refused,
        -> Unit
    }

/** Whose the buffer is while a read's block has it: a keeping read at the stream's end hands it back to the loop. */
internal fun lentAs(
    unread: Unread,
    met: ReadEnd,
): ReadHold =
    when (met) {
        is ReadEnd.Open -> ReadHold.Lent
        is ReadEnd.Ended ->
            when (unread) {
                Unread.Kept -> ReadHold.LentLast
                Unread.Dropped -> ReadHold.Lent
            }
    }

/** The end most streams meet, made once. */
private val FINISHED = ReadEnd.Ended(ReadNext.Ended(ScopedRead.End.PeerFinished))

/** How the loop answers reads once the stream gave [why]. */
internal fun readEndOf(why: ScopedRead.End): ReadEnd.Ended =
    when (why) {
        is ScopedRead.End.PeerFinished -> FINISHED
        is ScopedRead.End.PeerReset, is ScopedRead.End.ConnectionEnded -> ReadEnd.Ended(ReadNext.Ended(why))
    }

/**
 * Inside: reads what quiche holds for [stream] into [bytes], after the bytes it keeps, until its room is full or
 * quiche has no more, and has [lend] watched by the connection's sweep; the end the stream gave, [met] when it gave none. The buffer is kept while the stream is busy.
 */
internal fun StreamTable.fill(
    stream: QuicStreamId,
    bytes: LentBytes,
    met: ReadEnd,
    lend: ReadLend,
): ReadEnd {
    if (met is ReadEnd.Ended) return met
    var end = met
    var until = bytes.until
    bytes.ready()
    lend.watched()
    while (end is ReadEnd.Open) {
        // A full buffer with more to come is grown, never past [LentBytes.ROOM] here: a bulk stream is there in two reads.
        if (until == bytes.room && !bytes.isFull()) {
            bytes.holds(bytes.from, until)
            bytes.grow()
            until = bytes.until
        }
        if (until >= bytes.room) break
        val read =
            io.recv(stream, bytes.address + until, bytes.room - until).fold(
                more = { it },
                last = { read ->
                    entry(stream).finished()
                    end = readEndOf(ScopedRead.End.PeerFinished)
                    read
                },
                nothingYet = { 0 },
                gone = {
                    end = readEndOf(ScopedRead.End.ConnectionEnded(publicEndOf(ConnEnd.Released)))
                    0
                },
                reset = { code ->
                    entry(stream).receiveEnded(Side.Reset(code))
                    end = readEndOf(ScopedRead.End.PeerReset(code))
                    0
                },
                error = { code ->
                    end = ReadEnd.Ended(ReadNext.Refused(Raised.ReadRefused(stream, code)))
                    0
                },
            )
        until += read
        if (read == 0) break
    }
    bytes.holds(bytes.from, until)
    return end
}
