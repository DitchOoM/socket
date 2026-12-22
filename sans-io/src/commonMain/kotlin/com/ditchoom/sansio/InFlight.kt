package com.ditchoom.sansio

import com.ditchoom.outcome.Failure
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.fetchAndIncrement
import kotlin.concurrent.atomics.minusAssign

/**
 * A session's in-flight places and its inbox. Callers reserve, submit and abandon from any thread; the lane drains,
 * settles and, once, sweeps. Lock-free: every decision about a place is one compare-and-set on its word, `seq shl 4 or
 * state`, so a number names only its own place (a stale holder answers [Settle.Superseded]). Nothing allocates after
 * construction.
 *
 * The inbox holds the numbers of submitted places, oldest first. It cannot overflow: an entry exists only for a place
 * that is [QUEUED], and there are at most [size] places.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class InFlightTable(
    private val max: Int,
    private val pause: Interleave,
) {
    val size: Int = 1 shl (Int.SIZE_BITS - (max - 1).countLeadingZeroBits())
    private val mask: Long = (size - 1).toLong()

    /** The places' words, ops and the inbox: made by the first reservation, so a session that never sends holds none of it. */
    private class Slots(
        size: Int,
    ) {
        val words = AtomicLongArray(size) { i -> ((i - size).toLong() and SEQ_MASK) shl STATE_BITS or FREE.toLong() }
        val ops = Array<Op>(size) { Vacant }
        val inbox = AtomicLongArray(size)
    }

    private sealed interface Made {
        object Not : Made

        class Yes(
            val slots: Slots,
        ) : Made
    }

    private val held = AtomicReference<Made>(Made.Not)

    private fun slots(): Slots {
        when (val now = held.load()) {
            is Made.Yes -> return now.slots
            Made.Not -> Unit
        }
        held.compareAndSet(Made.Not, Made.Yes(Slots(size)))
        return (held.load() as Made.Yes).slots
    }

    private val words: AtomicLongArray get() = slots().words
    private val ops: Array<Op> get() = slots().ops
    private val inbox: AtomicLongArray get() = slots().inbox
    private val taken = AtomicInt(0)
    private val ticket = AtomicLong(0)
    private val sealed = AtomicInt(OPEN)

    private val inboxTail = AtomicLong(0)
    private var inboxHead = 0L

    /** Places reserved and not yet freed. */
    val inFlight: Int get() = taken.load()

    /** A place for [op]: its number, [FULL] at [max] places, or [ENDED] once the session has ended. Any thread. */
    fun reserve(op: Op): Long {
        if (sealed.load() == SEALED) return ENDED
        while (true) {
            val n = taken.load()
            if (n >= max) return FULL
            if (taken.compareAndSet(n, n + 1)) break
        }
        while (true) {
            // A free place exists: fewer than `max` are taken by others and `size >= max`. A ticket whose slot is busy
            // is skipped; a stale ticket that wins a free slot is still a number no other place ever had.
            val t = ticket.fetchAndIncrement() and SEQ_MASK
            val i = (t and mask).toInt()
            val w = words.loadAt(i)
            if (state(w) != FREE || !words.compareAndSetAt(i, w, word(t, CLAIMING))) continue
            ops[i] = op
            pause.at(Interleave.RESERVE_CLAIMED)
            words.storeAt(i, word(t, RESERVED))
            pause.at(Interleave.RESERVE_STORED)
            // A sweep that read this slot while it was claiming skipped it; one that read it reserved has ended it.
            if (sealed.load() == SEALED && words.compareAndSetAt(i, word(t, RESERVED), word(t, FREE))) {
                taken -= 1
                return ENDED
            }
            return t
        }
    }

    /** Queues [seq]'s place for the lane, then calls [wake]. Any thread. */
    fun submit(
        seq: Long,
        wake: LaneWake,
    ): Submit {
        val i = (seq and mask).toInt()
        while (true) {
            // Sealed first: once the session has ended, no place is queued (the sweep ends it or has).
            if (sealed.load() == SEALED) return Submit.Gone
            val w = words.loadAt(i)
            if (w ushr STATE_BITS != seq || state(w) != RESERVED) return Submit.Gone
            if (!words.compareAndSetAt(i, w, word(seq, QUEUED))) continue
            val at = inboxTail.fetchAndIncrement()
            pause.at(Interleave.SUBMIT_QUEUED)
            inbox.storeAt((at and mask).toInt(), seq + 1)
            wake.wake()
            return Submit.Queued
        }
    }

    /**
     * The caller stopped waiting. A place never submitted is freed now; a submitted one stays until the protocol settles
     * it, and its op is never called again. Once the session has ended, every place is the sweep's: [Settle.AlreadySettled].
     * Any thread.
     */
    fun abandon(seq: Long): Settle {
        val i = (seq and mask).toInt()
        while (true) {
            // Sealed first: the sweep decides every place still held, and calls its op.
            if (sealed.load() == SEALED) return if (words.loadAt(i) ushr STATE_BITS == seq) Settle.AlreadySettled else Settle.Superseded
            val w = words.loadAt(i)
            if (w ushr STATE_BITS != seq) return Settle.Superseded
            when (state(w)) {
                FREE -> return Settle.AlreadySettled
                CLAIMING -> return Settle.Superseded
                RESERVED ->
                    if (words.compareAndSetAt(i, w, word(seq, FREE))) {
                        taken -= 1
                        return Settle.Settled
                    }
                else -> {
                    if (w and ABANDONED != 0L) return Settle.AlreadySettled
                    if (words.compareAndSetAt(i, w, w or ABANDONED)) return Settle.Settled
                }
            }
        }
    }

    /** The operation placed at [seq], for whoever reserved it and has not submitted it yet. Any thread. */
    fun opAt(seq: Long): Op = ops[(seq and mask).toInt()]

    /** [seq]'s slot: `0 until size`, held by no other live place, fixed for the place's life. Any thread. */
    fun slotOf(seq: Long): Int = (seq and mask).toInt()

    /**
     * [seq]'s place reached a milestone short of settling: its op's `reached` runs unless the caller abandoned it. An
     * abandon racing it is ordered after it: that one call may finish, and nothing is told after. Lane only.
     */
    fun reach(
        seq: Long,
        milestone: OpResult,
    ): Settle {
        val i = (seq and mask).toInt()
        val w = words.loadAt(i)
        if (w ushr STATE_BITS != seq) return Settle.Superseded
        return when (state(w)) {
            FREE -> Settle.AlreadySettled
            RAN -> {
                pause.at(Interleave.REACH_READ)
                if (w and ABANDONED == 0L) ops[i].reached(milestone)
                Settle.Settled
            }
            else -> throw PlaceNotRun(Seq(seq))
        }
    }

    /** Runs every queued op, oldest first. Lane only. */
    fun drain(now: Nanos) {
        if (held.load() == Made.Not) return
        while (true) {
            val e = (inboxHead and mask).toInt()
            val entry = inbox.loadAt(e)
            // Empty, or a submit between its ticket and its store: that submit wakes the lane after storing.
            if (entry == 0L) return
            inbox.storeAt(e, 0L)
            inboxHead++
            val seq = entry - 1
            val i = (seq and mask).toInt()
            while (true) {
                val w = words.loadAt(i)
                if (w ushr STATE_BITS != seq || state(w) != QUEUED) break
                if (words.compareAndSetAt(i, w, word(seq, RAN) or (w and ABANDONED))) {
                    ops[i].run(now)
                    break
                }
            }
        }
    }

    /** Frees [seq]'s place; its op's `settled` runs unless the caller abandoned it. Lane only. */
    fun settle(
        seq: Long,
        outcome: OpResult,
    ): Settle {
        val i = (seq and mask).toInt()
        while (true) {
            val w = words.loadAt(i)
            if (w ushr STATE_BITS != seq) return Settle.Superseded
            when (state(w)) {
                FREE -> return Settle.AlreadySettled
                RAN -> {
                    val op = ops[i]
                    pause.at(Interleave.SETTLE_READ)
                    if (!words.compareAndSetAt(i, w, word(seq, FREE))) continue
                    taken -= 1
                    if (w and ABANDONED == 0L) op.settled(outcome)
                    return Settle.Settled
                }
                else -> throw PlaceNotRun(Seq(seq))
            }
        }
    }

    /**
     * The session ended for good: no place is reserved again, every place still held is freed and its op's `ended`
     * runs (unless abandoned), and the inbox is emptied. Lane only, once.
     */
    fun sweep(end: Failure) {
        sealed.store(SEALED)
        pause.at(Interleave.SWEEP_SEALED)
        if (held.load() == Made.Not) return
        for (i in 0 until size) {
            while (true) {
                val w = words.loadAt(i)
                val s = state(w)
                // A claiming reserver sees the seal after it stores and frees its own place.
                if (s == FREE || s == CLAIMING) break
                val op = ops[i]
                if (!words.compareAndSetAt(i, w, word(w ushr STATE_BITS, FREE))) continue
                taken -= 1
                if (w and ABANDONED == 0L) op.ended(end)
                break
            }
        }
        while (true) {
            val e = (inboxHead and mask).toInt()
            if (inbox.loadAt(e) == 0L) return
            inbox.storeAt(e, 0L)
            inboxHead++
        }
    }

    private fun state(w: Long): Int = (w and STATE_MASK).toInt()

    private fun word(
        seq: Long,
        state: Int,
    ): Long = seq shl STATE_BITS or state.toLong()

    private object Vacant : Op() {
        override fun run(now: Nanos) = Unit

        override fun settled(outcome: OpResult) = Unit

        override fun ended(end: Failure) = Unit

        override fun save(into: CallBuilder) = Unit
    }

    companion object {
        const val FULL: Long = -1L
        const val ENDED: Long = -2L

        private const val FREE = 0
        private const val CLAIMING = 1
        private const val RESERVED = 2
        private const val QUEUED = 3
        private const val RAN = 4
        private const val ABANDONED = 8L
        private const val STATE_MASK = 7L
        private const val STATE_BITS = 4
        private const val SEQ_MASK: Long = (1L shl (64 - STATE_BITS)) - 1
        private const val OPEN = 0
        private const val SEALED = 1
    }
}

/**
 * Named points inside the session's lock-free code where a test can run a racing call, forcing one interleaving
 * deterministically. The session's own is [None].
 */
internal fun interface Interleave {
    fun at(point: Int)

    companion object {
        /** A reserver won its slot and has not yet published the place. */
        const val RESERVE_CLAIMED = 1

        /** A reserver published the place and has not yet looked for the seal. */
        const val RESERVE_STORED = 2

        /** A submitter queued its place and has not yet stored the inbox entry. */
        const val SUBMIT_QUEUED = 3

        /** A settle read the place's op and has not yet freed it. */
        const val SETTLE_READ = 4

        /** The sweep sealed the table and has not yet decided any place. */
        const val SWEEP_SEALED = 5

        /** A milestone read its place, not abandoned, and has not yet told the op. */
        const val REACH_READ = 6

        val None: Interleave = Interleave { }
    }
}
