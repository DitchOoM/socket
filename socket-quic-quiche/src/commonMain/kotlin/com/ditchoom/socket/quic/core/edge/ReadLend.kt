@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.QuicStreamId
import com.ditchoom.socket.quic.ScopedRead
import com.ditchoom.socket.quic.core.conn.CallerPlace
import com.ditchoom.socket.quic.core.conn.HeldTake
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.Landed
import com.ditchoom.socket.quic.core.observe.OpEndWhy
import com.ditchoom.socket.quic.core.observe.OpKind
import com.ditchoom.socket.quic.core.observe.OpMark
import com.ditchoom.socket.quic.core.observe.OpPlace
import com.ditchoom.socket.quic.core.observe.Queue
import com.ditchoom.socket.quic.core.stream.InHand
import com.ditchoom.socket.quic.core.stream.Retry
import com.ditchoom.socket.quic.core.udp.NativeBytes
import com.ditchoom.socket.quic.core.udp.ReadAddress
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.coroutines.resume
import kotlin.time.Duration

/**
 * A stream's read buffer ([LENT_ROOM] bytes) and who has it ([ReadHold]): the loop while it is Idle or a read waits, a
 * read's block while it is Lent. Every move between them is one compare-and-set, and only the holder frees the buffer
 * once it is let go, so the loop never reads into freed memory and no block reads memory the loop freed. Any thread;
 * a move that needs the loop schedules [inbox].
 *
 * The bytes a keeping read's block left are in the buffer, [from] until [until], and are whoever's has the buffer: so
 * one reader at a time sees them, and they are freed with it.
 */
@Queue
internal class ReadLend(
    private val connection: CoreConnection,
    private val stream: QuicStreamId,
    private val inbox: ReadInbox,
) {
    // The connection keeps one idle read buffer: a stream takes it, and gives it back for the next stream to take.
    private val held = connection.edge.reads.take(LENT_ROOM, connection.bufferFactory)
    private val lent = held.buffer
    val address =
        when (val at = NativeBytes.addressOf(lent)) {
            is ReadAddress.At -> at.address
            is ReadAddress.NotAddressable -> {
                lent.freeNativeMemory()
                raise(Raised.FactoryNotNative(lent), QuicCloseCircumstance.Ended)
            }
        }
    private val bytes = ReadNext.Lent(lent)
    private val hold = AtomicReference<ReadHold>(ReadHold.Idle)

    /**
     * Where the bytes not taken yet are in the buffer. Written by whoever has the buffer, the loop before it lends
     * and a block's caller before it returns; the hold's moves order the two.
     */
    private var from = 0
    private var until = 0

    fun now(): ReadHold = hold.load()

    /** The loop's, while it has the buffer: where the kept bytes start and end. */
    fun keptFrom(): Int = from

    fun keptUntil(): Int = until

    // ---- the caller ----

    /** Parks until the stream's next bytes, its end, or [bound]; after the connection's end, what it held for the stream. */
    suspend fun next(
        bound: Duration,
        place: CallerPlace,
        need: Int,
        unread: Unread,
    ): ReadNext {
        when (val now = hold.load()) {
            is ReadHold.Idle -> Unit
            is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.Passing,
            is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
            -> return notIdle(now, need)
        }
        val ops = connection.ops
        val mark = ops.mark(OpKind.ScopedRead)
        // No cancellation handler is installed, as one makes every resume allocate: a cancelled caller withdraws here.
        var came = ReadReturn.Cancelled
        try {
            return parked(bound, place, mark, need, unread).also {
                came = ReadReturn.Answered
                ops.took(mark, stream.id, it)
            }
        } finally {
            when (came) {
                ReadReturn.Cancelled -> withdrawn().also { ops.ended(mark, stream.id, OpEndWhy.Cancelled) }
                ReadReturn.Answered -> Unit
            }
        }
    }

    /** The read [mark] parks, claiming its submit's record first, so the stages the loop records come after it. */
    private suspend fun parked(
        bound: Duration,
        place: CallerPlace,
        mark: OpMark,
        need: Int,
        unread: Unread,
    ): ReadNext =
        suspendCancellableCoroutine { caller ->
            connection.ops.submitted(mark, stream.id) {
                when (val parked = park(ReadHold.Waiting(caller, bound, mark, need, unread))) {
                    is ReadPark.Parked -> inbox.scheduled(place)
                    is ReadPark.Answered ->
                        OpPlace.Refused.also { caller.resume(parked.next) { _, answer, _ -> answer.freeUntaken() } }
                }
            }
        }

    /** A read parks as [waiting]; or, the buffer not the loop's to lend, what it gets instead. */
    private fun park(waiting: ReadHold.Waiting): ReadPark =
        if (hold.compareAndSet(ReadHold.Idle, waiting)) ReadPark.Parked else ReadPark.Answered(notIdle(hold.load(), waiting.need))

    /**
     * The read's caller was cancelled. Still waiting, the read withdraws and the loop lets its deadline go; cancelled as
     * bytes landed, it never runs its block and the buffer is the loop's again. A stream has one reader, so the wait or
     * the lent buffer is this caller's, and the bytes its block never saw stay kept.
     */
    fun withdrawn() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Waiting -> if (hold.compareAndSet(now, ReadHold.Idle)) return inbox.schedule(CallerPlace.HandToLoop)
                is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.LeavingLent, is ReadHold.SpentLent,
                -> return returned()
                is ReadHold.Idle, is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.Left, is ReadHold.Spent -> return
            }
        }
    }

    /**
     * The read's block is done with [bytes]. What it left of the stream's own buffer is kept or dropped as [unread]
     * says, and the buffer is the loop's again, or goes back. Bytes the connection's end held for the stream
     * ([ReadNext.Held]) go back to it when some are left to keep, and are freed otherwise.
     */
    fun done(
        bytes: ReadBuffer,
        unread: Unread,
    ) {
        if (bytes === lent) {
            when (hold.load()) {
                is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.LeavingLent, is ReadHold.SpentLent -> {
                    from =
                        when (unread) {
                            Unread.Kept -> lent.position().coerceIn(from, until)
                            Unread.Dropped -> until
                        }
                    return returned()
                }
                // After the connection's end the buffer came back as bytes the end holds: no longer this stream's own.
                is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.Left,
                is ReadHold.Spent,
                -> Unit
            }
        }
        when (unread) {
            Unread.Kept -> if (bytes.remaining() > 0 && bytes is PlatformBuffer) connection.edge.putBack(stream, bytes) else bytes.freeIfNeeded()
            Unread.Dropped -> bytes.freeIfNeeded()
        }
        connection.edge.returned(stream)
    }

    /** The read's block returned, or its caller never ran it: the buffer is the loop's again, or goes back. */
    fun returned() {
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
                // Nor once the connection ended: what the block left is the first of what the end holds for the stream.
                is ReadHold.EndedLent -> if (heldBack(now)) break
                is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.Left,
                is ReadHold.Spent,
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
                is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent,
                is ReadHold.SpentLent,
                -> return
            }
        }
        inbox.schedule(CallerPlace.HandToLoop)
    }

    /**
     * A receiver takes the stream: a parked read meets the close, and the buffer waits for the loop to move what it
     * keeps to the receiver. While a block has the bytes the stream is its read's, and nothing changes.
     */
    fun passOn(): Pass {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle -> if (hold.compareAndSet(now, ReadHold.Passing)) return Pass.Passed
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
    fun discard() = connection.edge.reads.keep(held)

    fun inHand(): InHand =
        when (hold.load()) {
            is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.LeavingLent, is ReadHold.SpentLent,
            -> InHand.Yes
            is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.Left,
            is ReadHold.Spent,
            -> InHand.No
        }

    /** What a read that needs [need] bytes gets when it finds the buffer not the loop's to lend. */
    fun notIdle(
        now: ReadHold,
        need: Int,
    ): ReadNext =
        when (now) {
            is ReadHold.Spent -> now.answer
            is ReadHold.Left -> afterEnd(need)
            is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Passing -> ReadNext.Closed
            // Idle again since it looked: another read came and went meanwhile.
            is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.SpentLent,
            is ReadHold.Idle,
            -> ReadNext.Busy
        }

    /**
     * What a read after the connection's end gets: the next piece of what the end held for the stream, when it has
     * the [need] bytes; the stream's end, or the close.
     */
    private fun afterEnd(need: Int): ReadNext =
        when (val held = connection.edge.take(stream)) {
            is HeldTake.Bytes ->
                if (held.buffer.remaining() < need) {
                    // The pieces the end holds are not joined: this one stays the next, for a read that needs no more.
                    connection.edge.putBack(stream, held.buffer)
                    ReadNext.Unmet(ScopedRead.End.ConnectionEnded(endNow()))
                } else {
                    ReadNext.Held(held.buffer)
                }
            is HeldTake.Finished -> ReadNext.Ended(ScopedRead.End.PeerFinished)
            is HeldTake.Reset -> ReadNext.Ended(ScopedRead.End.PeerReset(held.code))
            is HeldTake.Closed -> ReadNext.Ended(ScopedRead.End.ConnectionEnded(endNow()))
        }

    private fun endNow() =
        when (val end = connection.end()) {
            is EdgeEnd.Ended -> publicEndOf(end.end)
            is EdgeEnd.Open -> publicEndOf(ConnEnd.Released)
        }

    // ---- the loop ----

    /**
     * Lends [waiting] the bytes [from] until [until], its block having the buffer [as]; [Landed.Late] when its caller
     * was cancelled first, which keeps them.
     */
    fun lend(
        waiting: ReadHold.Waiting,
        from: Int,
        until: Int,
        how: ReadHold,
    ): Landed {
        holds(from, until)
        lent.setLimit(until)
        lent.position(from)
        // Without a cancellation handler on the wait, this resume allocates nothing.
        return woken(waiting, how, bytes) { connection.edge.handed.add(stream, inbox) }
    }

    /** The loop has the bytes [from] until [until] in the buffer, for a read that still waits or the next one. */
    fun holds(
        from: Int,
        until: Int,
    ) {
        this.from = from
        this.until = until
    }

    /** Moves the kept bytes to the buffer's start, so the room after them is whole again. */
    fun compact() {
        val kept = until - from
        var moved = 0
        // Each step copies into bytes it does not read from: a kept run longer than its distance moves in steps.
        while (moved < kept) {
            val step = minOf(from, kept - moved)
            NativeBytes.copy(address + from + moved, address + moved, step)
            moved += step
        }
        holds(0, kept)
    }

    /** The receiver that took the stream copies what is kept into [into], and the buffer goes back. */
    fun passTo(into: PlatformBuffer): Int {
        if (!hold.compareAndSet(ReadHold.Passing, ReadHold.Left)) return 0
        val kept = until - from
        if (kept > 0) {
            lent.setLimit(until)
            lent.position(from)
            into.write(lent)
        }
        connection.edge.reads.keep(held)
        return kept
    }

    /** The receiver that took the stream ended before it took what is kept: the buffer goes back. */
    fun dropPassed() {
        free(ReadHold.Passing, ReadHold.Left)
    }

    /**
     * Moves the waiting read [waiting] to [to] and resumes it with [next], after [ahead]; [Landed.Late] when it moved
     * first. Recorded as the read's wake.
     */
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

    /** Answers the parked read with [next], no bytes lent: nothing to free if its caller was cancelled, so a plain resume. */
    fun answer(next: ReadNext) {
        when (val now = hold.load()) {
            is ReadHold.Waiting -> woken(now, ReadHold.Idle, next)
            is ReadHold.Idle, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.Passing,
            is ReadHold.LeavingLent, is ReadHold.Leaving, is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
            -> Unit
        }
    }

    /**
     * The stream met [end], which every read answers once nothing is kept: the buffer goes back now, or when the
     * dropping block that has it returns. [Retry.Again] while bytes are kept, a keeping block has it, or a receiver is
     * taking it: the loop still has it to settle.
     */
    fun spent(end: ReadEnd.Ended): Retry {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle -> if (from < until) return Retry.Again else if (free(now, end.spent)) return Retry.Settled
                is ReadHold.Lent -> if (hold.compareAndSet(now, end.spentLent)) return Retry.Settled
                is ReadHold.LentLast, is ReadHold.Passing -> return Retry.Again
                is ReadHold.Waiting, is ReadHold.EndedLent, is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left,
                is ReadHold.Spent, is ReadHold.SpentLent,
                -> return Retry.Settled
            }
        }
    }

    /** The stream let go of the buffer and no block has it: it goes back. */
    fun leave() {
        free(ReadHold.Leaving, ReadHold.Left)
    }

    /**
     * The connection ended: what the buffer keeps is the first of what the end holds for the stream, a parked read
     * takes what the end holds, and the buffer goes back once no block has it.
     */
    fun connectionEnded() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle -> if (heldBack(now)) return
                is ReadHold.Leaving, is ReadHold.Passing -> if (free(now, ReadHold.Left)) return
                is ReadHold.Waiting -> {
                    val landed =
                        connection.ops.woken(now.mark, stream.id) {
                            if (heldBack(now)) {
                                now.caller.resume(afterEnd(now.need)) { _, answer, _ -> answer.freeUntaken() }
                                Landed.First
                            } else {
                                Landed.Late
                            }
                        }
                    if (landed == Landed.First) return
                }
                is ReadHold.Lent, is ReadHold.LentLast -> if (hold.compareAndSet(now, ReadHold.EndedLent)) return
                is ReadHold.EndedLent, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent -> return
            }
        }
    }

    /**
     * After the connection's end, moves [from], a state in which this thread has the buffer, to Left: the buffer goes
     * to the end's held bytes when it keeps some, and back otherwise. False when [from] moved first.
     */
    private fun heldBack(from: ReadHold): Boolean {
        if (this.from == until) return free(from, ReadHold.Left)
        if (!hold.compareAndSet(from, ReadHold.Left)) return false
        lent.setLimit(until)
        lent.position(this.from)
        connection.edge.putBack(stream, lent)
        return true
    }

    /** Moves [from] to [to], a state in which nobody has the buffer, and frees it; false when [from] moved first. */
    private fun free(
        from: ReadHold,
        to: ReadHold,
    ): Boolean {
        if (!hold.compareAndSet(from, to)) return false
        connection.edge.reads.keep(held)
        return true
    }

    companion object {
        const val LENT_ROOM = 65_536
    }
}
