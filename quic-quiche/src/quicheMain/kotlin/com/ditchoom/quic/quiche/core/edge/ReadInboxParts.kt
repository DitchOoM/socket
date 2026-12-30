package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.ReadAtLeast
import com.ditchoom.quic.ScopedRead
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.OpId
import com.ditchoom.quic.quiche.core.observe.OpKind
import com.ditchoom.quic.quiche.core.observe.OpMark
import com.ditchoom.quic.quiche.core.stream.Side
import com.ditchoom.quic.quiche.core.stream.StreamTable
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Runnable
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume
import kotlin.jvm.JvmInline
import kotlin.time.Duration

/** What a read of a [ReadInbox] is answered. */
internal sealed interface ReadNext {
    /** The stream's buffer, lent until the read's block returns; one per stream, made once. */
    class Lent(
        val bytes: ReadBuffer,
    ) : ReadNext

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
    ) : ReadNext {
        /** What the read's caller is told, made with it. */
        val told = ScopedRead.EndedShort(end)
    }

    data object DeadlinePassed : ReadNext

    /** The stream reads no more: it was stopped, or a receiver took it. */
    data object Closed : ReadNext

    /** Another read of the stream is still out: a stream has one reader at a time. */
    data object Busy : ReadNext

    /** The job of the read's caller, in [caller], was cancelled while it waited: the read was withdrawn. Made only then. */
    class Cancelled(
        val caller: CoroutineContext,
    ) : ReadNext

    /** quiche refused the read, or the read's own attempt threw. */
    class Refused(
        val failure: Raised,
    ) : ReadNext
}

/** What becomes of the bytes a read's block leaves unread. */
internal enum class Unread { Dropped, Kept }

/** What a receiver that took a stream's reads over is told when it asks for the bytes they kept. */
internal enum class PassedOn {
    /** They are the receiver's from here. */
    Taken,

    /** The ended connection puts them to rest just now: the receiver is called once they do. */
    Later,

    /** The stream was let go meanwhile, with what was kept. */
    LetGo,
}

/** Whether a receiver took a stream's reads over, or a read's block still has its bytes. */
internal enum class Pass { Passed, InRead }

/**
 * What a read waits for, in one word: [need] bytes in one piece in the low bits, at most [FRAME_MAX_BYTES], and what becomes of the bytes its block leaves ([unread]) above them.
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
        ): ReadWant = ReadWant((unread.ordinal shl UNREAD_SHIFT) or atLeast.bytes.toIntClamped())

        /** A receive's read: [need] bytes of a frame in one piece, from one to [FRAME_MAX_BYTES], what is left kept. */
        fun frame(need: Int): ReadWant = ReadWant((Unread.Kept.ordinal shl UNREAD_SHIFT) or need.coerceIn(1, FRAME_MAX_BYTES))
    }
}

/** A receive's parked read: a [ReadHold.Waiting] that carries its [question], so only a receive's read is larger than a plain read's. */
internal class FrameWaiting(
    caller: Continuation<ReadNext>,
    bound: Duration,
    id: OpId,
    want: ReadWant,
    epoch: Int,
    watch: DisposableHandle,
    override val question: FrameQuestion,
) : ReadHold.Waiting(caller, bound, id, want, epoch, watch)

/** A plain parked read: it asks nothing of the loop, and holds no more than a [ReadHold.Waiting] does. */
internal class PlainWaiting(
    caller: Continuation<ReadNext>,
    bound: Duration,
    id: OpId,
    want: ReadWant,
    epoch: Int,
    watch: DisposableHandle,
) : ReadHold.Waiting(caller, bound, id, want, epoch, watch) {
    override val question: Question get() = NoQuestion
}

/** The parked read of [caller] for [want] that asks [question] of the loop. */
internal fun waitingFor(
    caller: Continuation<ReadNext>,
    bound: Duration,
    id: OpId,
    want: ReadWant,
    epoch: Int,
    watch: DisposableHandle,
    question: Question,
): ReadHold.Waiting =
    when (question) {
        is FrameQuestion -> FrameWaiting(caller, bound, id, want, epoch, watch, question)
        is NoQuestion -> PlainWaiting(caller, bound, id, want, epoch, watch)
    }

/** Who has a [ReadInbox]'s buffer, and whether a read waits. */
internal sealed interface ReadHold {
    /** The loop has it; no read waits. */
    data object Idle : ReadHold

    /**
     * The loop has it; [caller] waits for what it [want]s, at most [bound], as the read [id], the [epoch]th of its stream.
     * [watch] is the watch of the caller's job, made before the read was published: the job's cancellation names this
     * read's [epoch], and whichever of an answer and the cancellation moves it off the hold resumes [caller], once. The
     * [question] is what the read asks of the loop: all the loop does for this read it does from here, never from state the
     * stream's next read may have changed.
     */
    sealed class Waiting(
        val caller: Continuation<ReadNext>,
        val bound: Duration,
        private val id: OpId,
        val want: ReadWant,
        val epoch: Int,
        private val watch: DisposableHandle,
    ) : ReadHold {
        /** What this read asks of the loop: nothing for a [PlainWaiting], a frame's for a receive's ([FrameWaiting]). */
        abstract val question: Question

        /** The read's mark, made where a stage is written. */
        val mark: OpMark get() = id.of(OpKind.ScopedRead)

        /**
         * The move off the hold was this read's: [caller] takes [next], and its job is watched no more. The watch goes first:
         * the caller runs at once, and a watch it makes for its next read before this one left the job's list is this one's
         * successor, whose removal makes kotlinx's removal marker for it, a 16 B allocation on the loop for each read.
         */
        fun answered(next: ReadNext) {
            watch.dispose()
            caller.resume(next)
        }

        /** The move off the hold was this read's, by its caller's job. */
        fun cancelled() = answered(ReadNext.Cancelled(caller.context))
    }

    /** A read's block has it. */
    data object Lent : ReadHold

    /**
     * A keeping read's block has it, and the stream gave its end ([spent] is what every read after answers): its return frees
     * it at once when the block kept nothing, so the next read is answered the end without waiting for the loop; with bytes
     * kept it hands the buffer back to the loop, which answers them first.
     */
    class LentLast(
        val spent: Spent,
    ) : ReadHold

    /** A block has it, and the connection ended: the block's return keeps what it left for the next read, or frees it. */
    data object EndedLent : ReadHold

    /** The connection ended and nobody has it; it keeps bytes, which the next read is lent before what the end holds. */
    data object EndedKept : ReadHold

    /**
     * The connection ended and the kept bytes are being put to rest, by the one thread that moved the hold here: it alone has the buffer until it moves
     * the hold on, to [EndedKept] or, when the stream let go meanwhile, to [Left].
     */
    sealed interface BeingRested : ReadHold {
        /** Nobody asked meanwhile. */
        data object Alone : BeingRested

        /** A read came meanwhile: the thread that rests the bytes answers it. */
        class For(
            val waiting: Waiting,
        ) : BeingRested

        /** The stream let go meanwhile: the thread that rests the bytes frees them. */
        data object LetGo : BeingRested

        /** A receiver took the stream meanwhile: the bytes are passed to it once they rest. */
        sealed interface ToReceiver : BeingRested

        /** It has not asked for them yet. */
        data object Passing : ToReceiver

        /** It asked for them ([passedTo]): the thread that rests them runs [ready] once it may ask again. */
        class Asked(
            val ready: Runnable,
        ) : ToReceiver
    }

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

/** [PlainState.Done] once the buffer went back for good: every read after is answered the end. */
internal fun ReadHold.plainState(): PlainState =
    when (this) {
        is ReadHold.Spent, is ReadHold.Left -> PlainState.Done
        is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.SpentLent, is ReadHold.EndedLent,
        is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.LeavingLent,
        -> PlainState.Open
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
        val lentLast = ReadHold.LentLast(spent)

        /** What a read that needs more bytes than are kept is answered. */
        val unmet: ReadNext =
            when (answer) {
                is ReadNext.Ended -> ReadNext.Unmet(answer.end)
                is ReadNext.Lent, is ReadNext.Held, is ReadNext.Unmet, is ReadNext.DeadlinePassed, is ReadNext.Closed,
                is ReadNext.Busy, is ReadNext.Refused, is ReadNext.Cancelled,
                -> answer
            }
    }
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
                Unread.Kept -> met.lentLast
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
 * Inside: reads what quiche holds for [stream] into [bytes], after those kept, until their room is full or quiche has no more; the end
 * the stream gave goes to [ended], the error quiche refused the read with to [refused]. Memory is taken before quiche is asked, so what
 * throws there finds the bytes unread, and goes back when quiche had none. quiche is never asked for no bytes to learn whether there
 * are some: such a read of a FIN alone leaves the stream readable, and a finished one in quiche's list of them for good.
 */
internal inline fun StreamTable.fill(
    stream: QuicStreamId,
    bytes: LentBytes,
    ended: (ScopedRead.End) -> Unit,
    refused: (Int) -> Unit,
) {
    if (bytes.until < bytes.room) bytes.comes()
    while (bytes.until < bytes.room) {
        val asked = bytes.room - bytes.until
        val filled =
            io.recv(stream, bytes.freeAt(), asked).fold(
                more = { read ->
                    bytes.grewBy(read)
                    // Quiche gives all it has in order: fewer than there was room for are the last.
                    if (read < asked) Filled.AllThereIs else Filled.MayBeMore
                },
                last = { read ->
                    bytes.grewBy(read)
                    readTheEnd(stream, Side.Finished)
                    ended(ScopedRead.End.PeerFinished)
                    Filled.AllThereIs
                },
                nothingYet = { Filled.AllThereIs },
                gone = {
                    ended(ScopedRead.End.ConnectionEnded(publicEndOf(ConnEnd.Released)))
                    Filled.AllThereIs
                },
                reset = { code ->
                    readTheEnd(stream, Side.Reset(code))
                    ended(ScopedRead.End.PeerReset(code))
                    Filled.AllThereIs
                },
                error = { code ->
                    refused(code)
                    Filled.AllThereIs
                },
            )
        if (filled == Filled.AllThereIs) break
    }
    bytes.settles()
}

/** Whether quiche may hold more for a stream than it gave. */
internal enum class Filled { MayBeMore, AllThereIs }
