@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.conn.CallerPlace
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.observe.OpId
import com.ditchoom.quic.quiche.core.observe.OpPlace
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonDisposableHandle
import kotlinx.coroutines.isActive
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.Continuation
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.intrinsics.intercepted
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlin.time.Duration

/**
 * A stream's read buffer ([bytes]) and who has it ([ReadHoldCell]): the loop lends it to a read, a block returns it,
 * and the connection's end keeps what it holds for the next read. Any thread; a move that needs the loop schedules
 * [inbox].
 */
@Queue
internal class ReadLend(
    private val connection: CoreConnection,
    private val stream: QuicStreamId,
    private val inbox: ReadInbox,
) : ReadHoldCell() {
    /** Inside only: this buffer among those that handed a read bytes. */
    private val listed = HandedRead(stream, this)

    /** The bytes the reads are lent; a receiver that took the stream has them from then on ([passed]). */
    val bytes = LentBytes(connection.edge.reads, connection.bufferFactory)

    /** The stream's reader only: the buffer whose frame a receive's block has, or [NotFramed]. */
    private var framed: Any = NotFramed

    /** The reads made so far: each one's number, which its caller's job's cancellation names. */
    private val epochs = AtomicInt(0)

    /** The read whose caller has not taken its answer yet, or [ReadHold.Idle]. */
    private val parkedAs = AtomicReference<ReadHold>(ReadHold.Idle)

    /**
     * The read [id] parks, claiming its submit's record first, so the stages the loop records come after it. The caller's
     * job is watched while it waits, by a handle the read lets go when it is answered; no object of a cancellable wait is
     * made.
     */
    suspend fun parked(
        bound: Duration,
        place: CallerPlace,
        id: OpId,
        want: ReadWant,
        question: Question,
    ): ReadNext = suspendCoroutineUninterceptedOrReturn { raw -> park(raw.intercepted(), raw.context, bound, place, id, want, question) }

    /** The answer at once when the buffer is not the loop's to lend, else [COROUTINE_SUSPENDED] with the read parked. */
    @OptIn(InternalCoroutinesApi::class)
    private fun park(
        caller: Continuation<ReadNext>,
        context: CoroutineContext,
        bound: Duration,
        place: CallerPlace,
        id: OpId,
        want: ReadWant,
        question: Question,
    ): Any {
        val epoch = epochs.incrementAndFetch()
        // The watch is made before the read is published, so it is in place whenever an answer lands.
        val watch = context[Job]?.invokeOnCompletion(onCancelling = true) { _ -> cancelledAt(epoch) } ?: NonDisposableHandle
        val waiting = waitingFor(caller, bound, id, want, epoch, watch, question)
        parkedAs.store(waiting)
        var parked = false
        connection.ops.submitted(waiting.mark, stream.id) {
            parked = moved(ReadHold.Idle, waiting)
            if (parked) {
                inbox.scheduled(place)
            } else if (waitsForRest(waiting)) {
                parked = true
                OpPlace.AfterEnd
            } else {
                OpPlace.Refused
            }
        }
        if (!parked) {
            // The buffer is not the loop's to lend: the read is answered without waiting.
            watch.dispose()
            return notIdle(want.need)
        }
        // Cancelled before the read was published: the watch found nothing to withdraw.
        if (!context.isActive) cancelledAt(epoch)
        return COROUTINE_SUSPENDED
    }

    /**
     * The caller of the read took [next], from its own thread, and the stage is recorded. A caller whose job was cancelled
     * as [next] landed throws instead, as a cancellable wait does: [cancelledAfter] gives back what [next] carried.
     */
    fun took(next: ReadNext): ReadNext {
        val read = parkedAs.exchange(ReadHold.Idle)
        if (read !is ReadHold.Waiting) return next
        val taken =
            if (read.caller.context.isActive) {
                next
            } else {
                cancelledAfter(next)
                ReadNext.Cancelled(read.caller.context)
            }
        connection.ops.took(read.mark, stream.id, taken)
        return taken
    }

    /**
     * The read's block is done with [lent]. What it left of the stream's own buffer is kept or dropped as [unread]
     * says, the buffer is fitted to the next read's [need] (at most [bound], see [LentBytes.fit]), and it is the loop's
     * again, or goes back; bytes the connection's end held go back to it.
     */
    fun done(
        lent: ReadBuffer,
        unread: Unread,
        need: Int,
        bound: Int,
    ) {
        if (bytes.isOwn(lent)) {
            bytes.left(unread)
            bytes.fit(need, bound)
            return returned()
        }
        connection.edge.heldDone(stream, lent, unread)
    }

    /** A receive's block has the frame in [bytes] until [frameDone]. */
    fun holdsFrame(bytes: ReadBuffer) {
        framed = bytes
    }

    /** A receive's block is done with its frame: the stream keeps the bytes after it. Nothing when no block has one. */
    fun frameDone() {
        val now = framed
        if (now is ReadBuffer) {
            framed = NotFramed
            done(now, Unread.Kept, 0, LentBytes.ROOM)
        }
    }

    /**
     * Lends [waiting] the bytes [from] until [until], held as [how] says; [Landed.Late] when it was cancelled first. [decoded] is
     * what the loop did with the frame at their start for [waiting]'s question: published only once [waiting] has the bytes.
     */
    fun lend(
        waiting: ReadHold.Waiting,
        from: Int,
        until: Int,
        how: ReadHold,
        decoded: LoopAnswer = LoopAnswer.None,
    ): Landed {
        // A frame the loop decoded has moved the position past itself: the bytes are shown as they stand.
        when (decoded) {
            LoopAnswer.None -> bytes.shows(from, until)
            LoopAnswer.Decoded, LoopAnswer.Broke -> bytes.holds(from, until)
        }
        return wake(waiting, how, bytes.answer, decoded) { connection.edge.handed.add(listed) }
    }

    /** The receiver that took the stream has what is kept, with its memory; it finds none when the stream was let go meanwhile. */
    fun passed(): LentBytes =
        if (moved(ReadHold.Passing, ReadHold.Left)) bytes else LentBytes(connection.edge.reads, connection.bufferFactory)

    override fun keptCount(): Int = bytes.kept()

    override fun rests() = bytes.rest()

    override fun heldBack(bytes: ReadBuffer) = connection.edge.heldDone(stream, bytes, Unread.Kept)

    override fun showsKept(need: Int): ReadNext {
        bytes.inHand(need)
        bytes.shows(bytes.from, bytes.until)
        return bytes.answer
    }

    override fun giveBack() = bytes.giveBack()

    override fun keptAtEnd() = connection.edge.keeps(stream, this)

    override fun readReturned() = connection.edge.returned(stream)

    /** Inside: the stream has no reader any more. */
    fun readerLeft() = connection.edge.handed.left(listed)

    override fun toLoop() = inbox.schedule(CallerPlace.HandToLoop)

    /** Where the stream's last read was made, which is where its block returns. */
    private var readAt = CallerPlace.HandToLoop

    fun readsAt(place: CallerPlace) {
        readAt = place
    }

    override fun settle() = inbox.schedule(readAt)

    override fun afterEnd(need: Int): ReadNext = connection.afterEnd(stream, need)

    override fun unmetAfterEnd(): ReadNext = connection.unmetAfterEnd()

    override fun woken(
        waiting: ReadHold.Waiting,
        to: ReadHold,
        next: ReadNext,
        decoded: LoopAnswer,
    ): Landed = wake(waiting, to, next, decoded)

    override fun wokenAtEnd(waiting: ReadHold.Waiting): Landed =
        connection.ops.woken(waiting.mark, stream.id) {
            if (ended(waiting) == AtEnd.Moved) {
                Landed.Late
            } else {
                waiting.answered(notIdle(waiting.want.need))
                Landed.First
            }
        }

    /**
     * Moves [waiting] to [to] and resumes it with [next], after [ahead] and the publishing of [decoded] to the ask [waiting] made;
     * [Landed.Late] when it moved first, and then nothing is published: a loop's answer reaches only the read it was decided for.
     */
    private inline fun wake(
        waiting: ReadHold.Waiting,
        to: ReadHold,
        next: ReadNext,
        decoded: LoopAnswer = LoopAnswer.None,
        ahead: () -> Unit = {},
    ): Landed =
        connection.ops.woken(waiting.mark, stream.id) {
            if (moved(waiting, to)) {
                ahead()
                inbox.publish(waiting.question, decoded)
                waiting.answered(next)
                Landed.First
            } else {
                Landed.Late
            }
        }
}

/** No receive's block has a frame. */
private object NotFramed
