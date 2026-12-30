@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.loop.Queue
import com.ditchoom.quic.quiche.core.observe.Landed
import com.ditchoom.quic.quiche.core.stream.Retry
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Who has a stream's read buffer ([ReadHold]): the loop while it is Idle or a read waits, a read's block while it is
 * Lent. Every move between them is one compare-and-set, and only the holder frees the buffer once it is let go, so the
 * loop never reads into freed memory and no block reads memory the loop freed. What a move does to the buffer, the
 * connection or a parked read is the subclass's. Any thread.
 */
@Queue
internal abstract class ReadHoldCell {
    private val hold = AtomicReference<ReadHold>(ReadHold.Idle)

    fun now(): ReadHold = hold.load()

    /** Moves [from] to [to]; false when another thread moved it first. */
    protected fun moved(
        from: ReadHold,
        to: ReadHold,
    ): Boolean = hold.compareAndSet(from, to)

    /** How many bytes the buffer keeps for the next read. */
    protected abstract fun keptCount(): Int

    /** The answer that lends a read after the end the kept bytes, or the next of them, [need] at least. */
    protected abstract fun showsKept(need: Int): ReadNext

    /**
     * The connection ended and the buffer keeps bytes for a read that may never come: they rest in memory nobody has to give back, and the buffer goes
     * back. Called by the thread that moved the hold to [ReadHold.BeingRested], which nobody else has the buffer in.
     */
    protected abstract fun rests()

    /** The read that was lent [bytes] the end held never ran its block: they are the next read's. */
    protected abstract fun heldBack(bytes: ReadBuffer)

    /** Nobody has the buffer any more: it goes back. */
    protected abstract fun giveBack()

    /** After the connection's end the buffer keeps bytes: the stream is unread until they are read or the caller lets go. */
    protected abstract fun keptAtEnd()

    /** A read returned: the stream is read once it owes nothing more. */
    protected abstract fun readReturned()

    /** The loop has a move of the buffer to make. */
    protected abstract fun toLoop()

    /**
     * A keeping read's block returned at the stream's end: the loop settles the stream (frees the buffer, lets the entry go).
     * From a thread that may enter the connection that runs here, without waking the loop thread; else it is handed to it.
     */
    protected abstract fun settle()

    /** What a read after the end that needs [need] bytes gets once the buffer keeps nothing. */
    protected abstract fun afterEnd(need: Int): ReadNext

    /** What a read after the end gets when fewer bytes are kept than it needs. */
    protected abstract fun unmetAfterEnd(): ReadNext

    /**
     * Moves [waiting] to [to] and resumes it with [next]; [Landed.Late] when it moved first. [decoded] is what the loop did for
     * [waiting]'s question: it is published to that question's ask after the move, by the move that wins, so a read the move
     * lost never has an answer written for it.
     */
    protected abstract fun woken(
        waiting: ReadHold.Waiting,
        to: ReadHold,
        next: ReadNext,
        decoded: LoopAnswer = LoopAnswer.None,
    ): Landed

    /** The connection ended while [waiting] parked: moved by [ended], it is answered as a read made after the end. */
    protected abstract fun wokenAtEnd(waiting: ReadHold.Waiting): Landed

    /**
     * The job of the caller of the [epoch]th read was cancelled, any thread: when that read still waits it withdraws and
     * its caller is answered [ReadNext.Cancelled]. A read an answer moved first is the caller's to take, and a later
     * read, which has an epoch of its own, is never touched.
     */
    fun cancelledAt(epoch: Int) {
        val now = hold.load()
        if (now is ReadHold.BeingRested.For && now.waiting.epoch == epoch) {
            if (hold.compareAndSet(now, ReadHold.BeingRested.Alone)) now.waiting.cancelled()
            return
        }
        if (now !is ReadHold.Waiting || now.epoch != epoch || !hold.compareAndSet(now, ReadHold.Idle)) return
        toLoop()
        now.cancelled()
    }

    /**
     * The job of a read's caller was cancelled while [next] was on its way to it: the caller throws and its block never
     * runs, so the bytes lent to it are the next read's, first and in order.
     */
    fun cancelledAfter(next: ReadNext) {
        when (next) {
            is ReadNext.Lent -> returned()
            is ReadNext.Held -> heldBack(next.bytes)
            is ReadNext.Ended, is ReadNext.Unmet, is ReadNext.DeadlinePassed, is ReadNext.Closed, is ReadNext.Busy,
            is ReadNext.Refused, is ReadNext.Cancelled,
            -> Unit
        }
    }

    /** The read's block returned, or its caller never ran it: the buffer is the loop's again, or goes back. */
    protected fun returned() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Lent -> if (hold.compareAndSet(now, ReadHold.Idle)) break
                // Nothing kept: the buffer goes back here and the stream is spent, so the next read is answered the end at once;
                // the loop still settles the stream's entry. Bytes kept: they are the loop's to answer, in order, before the end.
                is ReadHold.LentLast ->
                    if (if (keptCount() == 0) free(now, now.spent) else hold.compareAndSet(now, ReadHold.Idle)) {
                        settle()
                        break
                    }
                is ReadHold.LeavingLent ->
                    if (hold.compareAndSet(now, ReadHold.Leaving)) {
                        toLoop()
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
                is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.Passing,
                is ReadHold.Leaving, is ReadHold.Left, is ReadHold.Spent,
                -> break
            }
        }
        readReturned()
    }

    /** The stream reads no more (a stop): a parked read meets the close, and the buffer goes back with what it kept. */
    fun letGo() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle -> if (hold.compareAndSet(now, ReadHold.Leaving)) break
                is ReadHold.Waiting -> if (woken(now, ReadHold.Leaving, ReadNext.Closed) == Landed.First) break
                is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent -> if (hold.compareAndSet(now, ReadHold.LeavingLent)) return
                is ReadHold.EndedKept -> if (free(now, ReadHold.Left)) return
                is ReadHold.BeingRested.ToReceiver -> return
                is ReadHold.BeingRested -> if (letGoAsItRests(now)) return
                is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent,
                is ReadHold.SpentLent,
                -> return
            }
        }
        toLoop()
    }

    /** A receiver takes the stream, unless a block has the bytes: a parked read meets the close, and the loop moves what is kept. */
    fun passOn(): Pass {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle, is ReadHold.EndedKept -> if (hold.compareAndSet(now, ReadHold.Passing)) return Pass.Passed
                is ReadHold.Waiting -> if (woken(now, ReadHold.Passing, ReadNext.Closed) == Landed.First) return Pass.Passed
                is ReadHold.BeingRested.LetGo, is ReadHold.BeingRested.ToReceiver -> return Pass.Passed
                is ReadHold.BeingRested.Alone -> if (hold.compareAndSet(now, ReadHold.BeingRested.Passing)) return Pass.Passed
                is ReadHold.BeingRested.For ->
                    if (hold.compareAndSet(now, ReadHold.BeingRested.Passing)) {
                        now.waiting.answered(ReadNext.Closed)
                        return Pass.Passed
                    }
                is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.LeavingLent, is ReadHold.SpentLent,
                -> return Pass.InRead
                is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.Left, is ReadHold.Spent -> return Pass.Passed
            }
        }
    }

    /** The stream lets go while [now] rests its bytes: a read that waits for them meets the close, and the thread that rests them frees them. */
    private fun letGoAsItRests(now: ReadHold.BeingRested): Boolean {
        if (now is ReadHold.BeingRested.LetGo) return true
        if (!hold.compareAndSet(now, ReadHold.BeingRested.LetGo)) return false
        if (now is ReadHold.BeingRested.For) now.waiting.answered(ReadNext.Closed)
        return true
    }

    /** [waiting] came while the ended connection's bytes are put to rest: true when it is answered once they are. */
    protected fun waitsForRest(waiting: ReadHold.Waiting): Boolean =
        hold.compareAndSet(ReadHold.BeingRested.Alone, ReadHold.BeingRested.For(waiting))

    /** The receiver [passOn] was for never came to be: the buffer is the loop's again, with what it kept, and the connection's end finds it there. */
    fun unpass() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Passing -> if (hold.compareAndSet(now, ReadHold.Idle)) return toLoop()
                is ReadHold.BeingRested.ToReceiver -> if (hold.compareAndSet(now, ReadHold.BeingRested.Alone)) return
                is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.EndedKept,
                is ReadHold.BeingRested, is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent,
                is ReadHold.SpentLent,
                -> return
            }
        }
    }

    /** The receiver [passOn] was for asks for the bytes the reads kept; told [PassedOn.Later], it is called through [ready] to ask again. */
    fun passedTo(ready: Runnable): PassedOn {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Passing -> if (hold.compareAndSet(now, ReadHold.Left)) return PassedOn.Taken
                is ReadHold.BeingRested.Passing -> if (hold.compareAndSet(now, ReadHold.BeingRested.Asked(ready))) return PassedOn.Later
                is ReadHold.BeingRested.Asked -> return PassedOn.Later
                is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.EndedKept,
                is ReadHold.BeingRested, is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent,
                is ReadHold.SpentLent,
                -> return PassedOn.LetGo
            }
        }
    }

    /** A read that needs [need] bytes finds the buffer not the loop's: after the end, what it keeps, then what the end held. */
    fun notIdle(need: Int): ReadNext {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Spent -> return now.answer
                is ReadHold.Left -> return afterEnd(need)
                is ReadHold.EndedKept ->
                    if (keptCount() < need) {
                        return unmetAfterEnd()
                    } else if (hold.compareAndSet(now, ReadHold.EndedLent)) {
                        return shownOrKept(need)
                    }
                is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Passing -> return ReadNext.Closed
                // Idle again since it looked: another read came and went meanwhile.
                is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.SpentLent,
                is ReadHold.Idle,
                -> return ReadNext.Busy
                // What another read left is being put to rest, or another read waits for it.
                is ReadHold.BeingRested.Alone, is ReadHold.BeingRested.For -> return ReadNext.Busy
                is ReadHold.BeingRested.LetGo, is ReadHold.BeingRested.ToReceiver -> return ReadNext.Closed
            }
        }
    }

    /** The kept bytes for the read that has them now; they are kept as before when the memory to show them in cannot be made. */
    private fun shownOrKept(need: Int): ReadNext {
        var shown = false
        try {
            return showsKept(need).also { shown = true }
        } finally {
            if (!shown) hold.compareAndSet(ReadHold.EndedLent, ReadHold.EndedKept).let { }
        }
    }

    /**
     * Answers [waiting], the parked read the loop looked at, with [next], no bytes lent: nothing to free if its caller was
     * cancelled, so a plain resume. [Landed.Late] when it moved first: its caller was cancelled, and a read parked since
     * is another read, whose need the answer was not decided for, so it waits for the loop's next look.
     */
    fun answer(
        waiting: ReadHold.Waiting,
        next: ReadNext,
    ): Landed = woken(waiting, ReadHold.Idle, next)

    /**
     * The stream met [end]: the buffer goes back now, or when the dropping block that has it returns. [Retry.Held]
     * while bytes are kept, a keeping block has it, or a receiver is taking it: the loop still has it to settle; [Retry.Again] while a read waits for the kept bytes.
     */
    fun spent(end: ReadEnd.Ended): Retry {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle ->
                    if (keptCount() > 0) {
                        return Retry.Held
                    } else if (free(now, end.spent)) {
                        return Retry.Settled
                    }
                is ReadHold.Lent -> if (hold.compareAndSet(now, end.spentLent)) return Retry.Settled
                is ReadHold.LentLast, is ReadHold.Passing -> return Retry.Held
                // A read parked since the lend (its block returned first): with bytes kept, the loop still answers it.
                is ReadHold.Waiting -> return if (keptCount() > 0) Retry.Again else Retry.Settled
                is ReadHold.EndedLent, is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.Leaving, is ReadHold.LeavingLent,
                is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
                -> return Retry.Settled
            }
        }
    }

    /** The stream let go of the buffer, or the receiver taking it ended first, and no block has it: it goes back. */
    fun leave() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Leaving, is ReadHold.Passing -> if (free(now, ReadHold.Left)) return
                is ReadHold.BeingRested.ToReceiver -> if (hold.compareAndSet(now, ReadHold.BeingRested.LetGo)) return
                is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.EndedKept,
                is ReadHold.BeingRested, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.Spent, is ReadHold.SpentLent,
                -> return
            }
        }
    }

    /** The connection ended: the buffer keeps what it has for the next read, and a parked read is that read. */
    fun connectionEnded() {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.Idle -> if (ended(now) != AtEnd.Moved) return
                is ReadHold.Leaving -> if (free(now, ReadHold.Left)) return
                // The receiver that took the stream hears the end itself, and takes what is kept then.
                is ReadHold.Passing -> return
                is ReadHold.Waiting -> if (wokenAtEnd(now) == Landed.First) return
                is ReadHold.Lent, is ReadHold.LentLast -> if (endedLent(now)) return
                is ReadHold.EndedLent, is ReadHold.EndedKept, is ReadHold.BeingRested, is ReadHold.LeavingLent, is ReadHold.Left,
                is ReadHold.Spent, is ReadHold.SpentLent,
                -> return
            }
        }
    }

    /** Moves [from] to [to], a state in which nobody has the buffer, and gives it back; false when [from] moved first. */
    protected fun free(
        from: ReadHold,
        to: ReadHold,
    ): Boolean {
        if (!hold.compareAndSet(from, to)) return false
        giveBack()
        return true
    }

    /** After the connection's end nobody has the buffer: it keeps what it has for the next read, or goes back. */
    protected fun ended(from: ReadHold): AtEnd {
        if (keptCount() == 0) return if (free(from, ReadHold.Left)) AtEnd.Freed else AtEnd.Moved
        // Won first: "the loop" may be any thread once the connection ended (work it refuses runs where it was handed over), so a stop or a read that
        // moves the hold from [from] may free the buffer at once.
        if (!hold.compareAndSet(from, ReadHold.BeingRested.Alone)) return AtEnd.Moved
        var at = AtEnd.Moved
        try {
            rests()
        } finally {
            // Bytes that found no memory to rest in stay where they are, for the next read all the same.
            at = rested(from)
        }
        return at
    }

    /** The bytes rest: the hold is moved on, and whoever came meanwhile has its answer. */
    private fun rested(from: ReadHold): AtEnd {
        while (true) {
            when (val now = hold.load()) {
                is ReadHold.BeingRested.LetGo -> if (free(now, ReadHold.Left)) return AtEnd.Freed
                is ReadHold.BeingRested.Alone, is ReadHold.BeingRested.For ->
                    if (hold.compareAndSet(now, ReadHold.EndedKept)) {
                        if (from !is ReadHold.EndedLent) known()
                        if (now is ReadHold.BeingRested.For) now.waiting.answered(notIdle(now.waiting.want.need))
                        return AtEnd.Kept
                    }
                is ReadHold.BeingRested.Passing -> if (hold.compareAndSet(now, ReadHold.Passing)) return AtEnd.Kept
                is ReadHold.BeingRested.Asked ->
                    if (hold.compareAndSet(now, ReadHold.Passing)) {
                        now.ready.run()
                        return AtEnd.Kept
                    }
                // Never: nobody but this thread moves the hold on from here.
                is ReadHold.Idle, is ReadHold.Waiting, is ReadHold.Lent, is ReadHold.LentLast, is ReadHold.EndedLent, is ReadHold.EndedKept,
                is ReadHold.Passing, is ReadHold.Leaving, is ReadHold.LeavingLent, is ReadHold.Left, is ReadHold.SpentLent,
                is ReadHold.Spent,
                -> return AtEnd.Moved
            }
        }
    }

    /** The connection ended while a block has the buffer: the end knows of the lend, for what the block may leave. */
    private fun endedLent(from: ReadHold): Boolean {
        if (!hold.compareAndSet(from, ReadHold.EndedLent)) return false
        known()
        return true
    }

    /**
     * The end tells the connection the buffer keeps bytes, after publishing it: a read that took them all and left the
     * buffer in between left the unread streams before the end put it there, so it leaves them again.
     */
    private fun known() {
        keptAtEnd()
        if (hold.load() is ReadHold.Left) readReturned()
    }
}
