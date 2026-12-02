@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.core.conn.CallerPlace
import com.ditchoom.socket.quic.core.observe.Landed
import com.ditchoom.socket.quic.core.observe.OpMark
import com.ditchoom.socket.quic.core.observe.OpPlace
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.stream.Retry
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.resume
import kotlin.time.Duration

/**
 * Who has a stream's read buffer ([ReadHold]): the loop while it is Idle or a read waits, a read's block while it is
 * Lent. Every move between them is one compare-and-set, and only the holder frees the buffer once it is let go, so the
 * loop never reads into freed memory and no block reads memory the loop freed. Any thread; a move that needs the loop
 * schedules [inbox].
 */
@Queue
internal class ReadLend(
    private val connection: CoreConnection,
    private val stream: QuicStreamId,
    private val inbox: ReadInbox,
) {
    val bytes = LentBytes(connection, stream)
    private val hold = AtomicReference<ReadHold>(ReadHold.Idle)

    fun now(): ReadHold = hold.load()

    /** The read [mark] parks, claiming its submit's record first, so the stages the loop records come after it. */
    suspend fun parked(
        bound: Duration,
        place: CallerPlace,
        mark: OpMark,
        need: Int,
        unread: Unread,
    ): ReadNext =
        suspendCancellableCoroutine { caller ->
            connection.ops.submitted(mark, stream.id) {
                if (hold.compareAndSet(ReadHold.Idle, ReadHold.Waiting(caller, bound, mark, need, unread))) {
                    inbox.scheduled(place)
                } else {
                    // The buffer is not the loop's to lend: the read is answered without waiting.
                    OpPlace.Refused.also { caller.resume(notIdle(need)) { _, answer, _ -> answer.freeUntaken() } }
                }
            }
        }

    /** The read's caller was cancelled: a waiting read withdraws; one cancelled as bytes landed keeps them for the next. */
    fun withdrawn() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Waiting -> if (hold.compareAndSet(now, ReadHold.Idle)) return inbox.schedule(CallerPlace.HandToLoop)
                is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.LeavingLent, is ReadHold.SpentLent,
                -> return returned()
                is ReadHold.Idle, is ReadHold.EndedKept, is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.Left,
                is ReadHold.Spent,
                -> return
            }
        }
    }

    /**
     * The read's block is done with [lent]. What it left of the stream's own buffer is kept or dropped as [unread]
     * says, and the buffer is the loop's again, or goes back; bytes the connection's end held go back to it.
     */
    fun done(
        lent: ReadBuffer,
        unread: Unread,
    ) {
        if (bytes.isOwn(lent)) {
            bytes.left(unread)
            return returned()
        }
        connection.edge.heldDone(stream, lent, unread)
    }

    /** The read's block returned, or its caller never ran it: the buffer is the loop's again, or goes back. */
    private fun returned() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Lent -> if (hold.compareAndSet(now, ReadHold.Idle)) break
                is ReadHold.LentLast ->
                    if (hold.compareAndSet(now, ReadHold.Idle)) {
                        inbox.schedule(CallerPlace.HandToLoop)
                        break
                    }
                is ReadHold.LeavingLent ->
                    if (hold.compareAndSet(now, ReadHold.Leaving)) {
                        inbox.schedule(CallerPlace.HandToLoop)
                        break
                    }
                // The loop reads into the buffer no more once the stream ended: the block's return frees it here.
                is ReadHold.SpentLent -> if (free(now, now.spent)) break
                // Nor once the connection ended: what the block left is the next read's, and the stream stays unread.
                is ReadHold.EndedLent ->
                    when (ended(now)) {
                        AtEnd.Kept -> return
                        AtEnd.Freed -> break
                        AtEnd.Moved -> Unit
                    }
                is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.EndedKept, is ReadHold.Passing, is ReadHold.Leaving,
                is ReadHold.Left, is ReadHold.Spent,
                -> break
            }
        }
        connection.edge.returned(stream)
    }

    /** The stream reads no more (a stop): a parked read meets the close, and the buffer goes back with what it kept. */
    fun letGo() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle -> if (hold.compareAndSet(now, ReadHold.Leaving)) break
                is ReadHold.Waiting -> if (woken(now, ReadHold.Leaving, ReadNext.Closed) == Landed.First) break
                is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent -> if (hold.compareAndSet(now, ReadHold.LeavingLent)) return
                is ReadHold.EndedKept -> if (free(now, ReadHold.Left)) return
                is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent,
                is ReadHold.SpentLent,
                -> return
            }
        }
        inbox.schedule(CallerPlace.HandToLoop)
    }

    /** A receiver takes the stream, unless a block has the bytes: a parked read meets the close, and the loop moves what is kept. */
    fun passOn(): Pass {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle, is ReadHold.EndedKept -> if (hold.compareAndSet(now, ReadHold.Passing)) return Pass.Passed
                is ReadHold.Waiting -> if (woken(now, ReadHold.Passing, ReadNext.Closed) == Landed.First) return Pass.Passed
                is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.LeavingLent, is ReadHold.SpentLent,
                -> return Pass.InRead
                is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.Left, is ReadHold.Spent -> return Pass.Passed
            }
        }
    }

    /** The receiver [passOn] was for never came to be: the buffer is the loop's again, with what it kept. */
    fun unpass() {
        hold.compareAndSet(ReadHold.Passing, ReadHold.Idle)
    }

    /** Never handed to the connection: another read made the stream's inbox first. */
    fun discard() = bytes.giveBack()

    /** A read that needs [need] bytes finds the buffer not the loop's: after the end, what it keeps, then what the end held. */
    fun notIdle(need: Int): ReadNext {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Spent -> return now.answer
                is ReadHold.Left -> return connection.afterEnd(stream, need)
                is ReadHold.EndedKept ->
                    if (bytes.until - bytes.from < need) {
                        return connection.unmetAfterEnd()
                    } else if (hold.compareAndSet(now, ReadHold.EndedLent)) {
                        bytes.shows(bytes.from, bytes.until)
                        return bytes.answer
                    }
                is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Passing -> return ReadNext.Closed
                // Idle again since it looked: another read came and went meanwhile.
                is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.SpentLent,
                is ReadHold.Idle,
                -> return ReadNext.Busy
            }
        }
    }

    /** Lends [waiting] the bytes [from] until [until], held as [how] says; [Landed.Late] when it was cancelled first. */
    fun lend(
        waiting: ReadHold.Waiting,
        from: Int,
        until: Int,
        how: ReadHold,
    ): Landed {
        bytes.shows(from, until)
        // Without a cancellation handler on the wait, this resume allocates nothing.
        return woken(waiting, how, bytes.answer) { connection.edge.handed.add(stream, inbox) }
    }

    /** The receiver that took the stream copies what is kept into [into], and the buffer goes back. */
    fun passTo(into: PlatformBuffer): Int {
        if (!hold.compareAndSet(ReadHold.Passing, ReadHold.Left)) return 0
        return bytes.copyKeptTo(into).also { bytes.giveBack() }
    }

    /** Answers the parked read with [next], no bytes lent: nothing to free if its caller was cancelled, so a plain resume. */
    fun answer(next: ReadNext) {
        when (val now = hold.load()) {
            is ReadHold.Waiting -> woken(now, ReadHold.Idle, next)
            is ReadHold.Idle, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.EndedKept,
            is ReadHold.Passing, is ReadHold.LeavingLent, is ReadHold.Leaving, is ReadHold.Left, is ReadHold.Spent,
            is ReadHold.SpentLent,
            -> Unit
        }
    }

    /**
     * The stream met [end]: the buffer goes back now, or when the dropping block that has it returns. [Retry.Again]
     * while bytes are kept, a keeping block has it, or a receiver is taking it: the loop still has it to settle.
     */
    fun spent(end: ReadEnd.Ended): Retry {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle ->
                    if (bytes.from < bytes.until) {
                        return Retry.Again
                    } else if (free(now, end.spent)) {
                        return Retry.Settled
                    }
                is ReadHold.Lent -> if (hold.compareAndSet(now, end.spentLent)) return Retry.Settled
                is ReadHold.LentLast, is ReadHold.Passing -> return Retry.Again
                is ReadHold.Waiting, is ReadHold.EndedLent, is ReadHold.EndedKept, is ReadHold.Leaving, is ReadHold.LeavingLent,
                is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
                -> return Retry.Settled
            }
        }
    }

    /** The stream let go of the buffer, or the receiver taking it ended first, and no block has it: it goes back. */
    fun leave() {
        if (!free(ReadHold.Leaving, ReadHold.Left)) free(ReadHold.Passing, ReadHold.Left)
    }

    /** The connection ended: the buffer keeps what it has for the next read, and a parked read is that read. */
    fun connectionEnded() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle -> if (ended(now) != AtEnd.Moved) return
                is ReadHold.Leaving, is ReadHold.Passing -> if (free(now, ReadHold.Left)) return
                is ReadHold.Waiting -> {
                    val landed =
                        connection.ops.woken(now.mark, stream.id) {
                            if (ended(now) == AtEnd.Moved) {
                                Landed.Late
                            } else {
                                now.caller.resume(notIdle(now.need)) { _, answer, _ -> answer.freeUntaken() }
                                Landed.First
                            }
                        }
                    if (landed == Landed.First) return
                }
                is ReadHold.Lent, is ReadHold.LentLast -> if (endedLent(now)) return
                is ReadHold.EndedLent, is ReadHold.EndedKept, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent,
                is ReadHold.SpentLent,
                -> return
            }
        }
    }

    /** Moves [waiting] to [to] and resumes it with [next], after [ahead]; [Landed.Late] when it moved first. */
    private inline fun woken(
        waiting: ReadHold.Waiting,
        to: ReadHold,
        next: ReadNext,
        ahead: () -> Unit = {},
    ): Landed =
        connection.ops.woken(waiting.mark, stream.id) {
            if (hold.compareAndSet(waiting, to)) {
                ahead()
                waiting.caller.resume(next)
                Landed.First
            } else {
                Landed.Late
            }
        }

    /** Moves [from] to [to], a state in which nobody has the buffer, and gives it back; false when [from] moved first. */
    private fun free(
        from: ReadHold,
        to: ReadHold,
    ): Boolean {
        if (!hold.compareAndSet(from, to)) return false
        bytes.giveBack()
        return true
    }

    /** The connection ended while a block has the buffer: the end knows of the lend, for what the block may leave. */
    private fun endedLent(from: ReadHold): Boolean {
        if (!hold.compareAndSet(from, ReadHold.EndedLent)) return false
        connection.edge.keeps(stream, this)
        return true
    }

    /** After the connection's end nobody has the buffer: it keeps what it has for the next read, or goes back. */
    private fun ended(from: ReadHold): AtEnd {
        if (bytes.from == bytes.until) return if (free(from, ReadHold.Left)) AtEnd.Freed else AtEnd.Moved
        if (!hold.compareAndSet(from, ReadHold.EndedKept)) return AtEnd.Moved
        if (from !is ReadHold.EndedLent) connection.edge.keeps(stream, this)
        return AtEnd.Kept
    }
}
