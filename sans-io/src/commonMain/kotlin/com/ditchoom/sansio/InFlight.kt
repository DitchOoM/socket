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
 *
 * While no link is up the lane takes places from the inbox to its [Shelf] and asks their ops what becomes of them ([offline]);
 * the next link runs what is still there first. A place on the shelf is [QUEUED], and [ASKING] only while its op is asked.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class InFlightTable(
    private val max: Int,
    private val pause: Interleave,
    private val ahead: Ahead = Ahead.Trusting,
    private val maxWaitingBytes: Long = Long.MAX_VALUE,
) {
    val size: Int = 1 shl (Int.SIZE_BITS - (max - 1).countLeadingZeroBits())
    private val mask: Long = (size - 1).toLong()

    /** The places, the inbox and what is counted of them: made by the first reservation, so a session that never sends holds none of it. */
    private class Slots(
        size: Int,
    ) {
        val words = AtomicLongArray(size) { i -> ((i - size).toLong() and SEQ_MASK) shl STATE_BITS or FREE.toLong() }
        val ops = Array<Op>(size) { Vacant }
        val inbox = AtomicLongArray(size)
        val inboxTail = AtomicLong(0)
        val taken = AtomicInt(0)
        val ticket = AtomicLong(0)

        /**
         * The bytes of the ops whose place no link has run ([Op.sendBytes]). Whoever moves a place out of that takes its bytes off, as it read
         * them ([bytesAt]) before the compare-and-set that moved it: after that the slot may be another op's.
         */
        val waiting = AtomicLong(0)
        val sizes = AtomicReference<Sizes>(Sizes.None)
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
        held.compareAndSet(Made.Not, Made.Yes(Slots(size))).let { }
        return (held.load() as Made.Yes).slots
    }

    private val words: AtomicLongArray get() = slots().words
    private val ops: Array<Op> get() = slots().ops
    private val inbox: AtomicLongArray get() = slots().inbox
    private val inboxTail: AtomicLong get() = slots().inboxTail
    private val taken: AtomicInt get() = slots().taken
    private val ticket: AtomicLong get() = slots().ticket
    private val waiting: AtomicLong get() = slots().waiting
    private val sizes: AtomicReference<Sizes> get() = slots().sizes

    /** Each slot's bytes as its op was placed. Made for the first op that holds any, so a protocol that says nothing pays nothing. */
    private sealed interface Sizes {
        object None : Sizes

        class Of(
            val slots: LongArray,
        ) : Sizes
    }

    /** Slot [i], which the caller claims, holds [bytes]. */
    private fun sized(
        i: Int,
        bytes: Long,
    ) {
        if (bytes != 0L && sizes.load() === Sizes.None) sizes.compareAndSet(Sizes.None, Sizes.Of(LongArray(size))).let { }
        val now = sizes.load()
        if (now is Sizes.Of) now.slots[i] = bytes
    }

    private fun bytesAt(i: Int): Long =
        when (val now = sizes.load()) {
            Sizes.None -> 0L
            is Sizes.Of -> now.slots[i]
        }

    private val sealed = AtomicInt(OPEN)

    private var inboxHead = 0L

    private sealed interface Shelving {
        object Never : Shelving

        class On(
            val shelf: Shelf,
        ) : Shelving
    }

    private val shelving = AtomicReference<Shelving>(Shelving.Never)

    /** What a recording is told of the operations the lane meets. Lane only. */
    var takes: Takes = Takes.None

    /** The place whose op the lane is asking, which that op may settle; [NOBODY] outside. Lane only. */
    private var asked = NOBODY

    /** How many places were settled in all. Lane only: a pass reads it before and after. */
    var settledEver = 0L
        private set

    /** Places reserved and not yet freed. */
    val inFlight: Int get() = counted({ 0 }) { it.taken.load() }

    /** The bytes that wait for a link. */
    val waitingBytes: Long get() = counted({ 0L }) { it.waiting.load() }

    /** What [count] reads of the places, or [none] when there never was one: a look makes nothing. */
    private inline fun <R> counted(
        none: () -> R,
        count: (Slots) -> R,
    ): R =
        when (val now = held.load()) {
            is Made.Yes -> count(now.slots)
            Made.Not -> none()
        }

    /** Whether [bytes] more may wait; counted when they may. One op larger than the bound is taken when nothing else waits. */
    private fun admits(bytes: Long): Boolean {
        if (bytes == 0L) return true
        while (true) {
            val now = waiting.load()
            if (now > 0L && bytes > maxWaitingBytes - now) return false
            if (waiting.compareAndSet(now, now + bytes)) return true
        }
    }

    /** [bytes] wait no longer: a link runs their op, or its memory is given back. Only who moved its place on. */
    private fun waitsNoMore(bytes: Long) {
        if (bytes != 0L) waiting -= bytes
    }

    /** A place for [op]: its number, [FULL] at [max] places or when its bytes would pass the bound, or [ENDED] once the session has ended. Any thread. */
    fun reserve(op: Op): Long {
        if (op.use == OpUse.Spent) throw CancelledOpReused()
        if (sealed.load() == SEALED) return ENDED
        while (true) {
            val n = taken.load()
            if (n >= max) return FULL
            if (taken.compareAndSet(n, n + 1)) break
        }
        val bytes = op.sendBytes.inWholeBytes
        if (!admits(bytes)) {
            taken -= 1
            return FULL
        }
        while (true) {
            // A free place exists: fewer than `max` are taken by others and `size >= max`. A ticket whose slot is busy
            // is skipped; a stale ticket that wins a free slot is still a number no other place ever had.
            val t = ticket.fetchAndIncrement() and SEQ_MASK
            val i = (t and mask).toInt()
            val w = words.loadAt(i)
            if (state(w) != FREE || !words.compareAndSetAt(i, w, word(t, CLAIMING))) continue
            ops[i] = op
            sized(i, bytes)
            pause.at(Interleave.RESERVE_CLAIMED)
            words.storeAt(i, word(t, RESERVED))
            pause.at(Interleave.RESERVE_STORED)
            // A sweep that read this slot while it was claiming skipped it; one that read it reserved has ended it.
            if (sealed.load() == SEALED && words.compareAndSetAt(i, word(t, RESERVED), word(t, FREE))) {
                waitsNoMore(bytes)
                taken -= 1
                return ENDED
            }
            return t
        }
    }

    /**
     * For a replay: the place [seq] itself for [op], which a recording says was given out here, whatever order its callers were recorded
     * in. [seq], [FULL] when that place cannot be taken, or [ENDED]. One thread.
     */
    fun reserveAs(
        seq: Long,
        op: Op,
    ): Long {
        if (sealed.load() == SEALED) return ENDED
        val i = (seq and mask).toInt()
        val w = words.loadAt(i)
        if (taken.load() >= max || state(w) != FREE) return FULL
        taken.fetchAndIncrement().let { }
        ops[i] = op
        words.storeAt(i, word(seq, RESERVED))
        if (ticket.load() <= seq) ticket.store(seq + 1)
        return seq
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
                CANCELLED, ASKING_CANCELLED -> return Settle.AlreadySettled
                RESERVED -> {
                    val op = ops[i]
                    val bytes = bytesAt(i)
                    if (words.compareAndSetAt(i, w, word(seq, FREE))) {
                        waitsNoMore(bytes)
                        taken -= 1
                        op.released()
                        return Settle.Settled
                    }
                }
                else -> {
                    if (w and ABANDONED != 0L) return Settle.AlreadySettled
                    if (words.compareAndSetAt(i, w, w or ABANDONED)) return Settle.Settled
                }
            }
        }
    }

    /**
     * Gives up [seq]'s place while no link ran it: one compare-and-set decides it against the lane. The op's memory is given back
     * here, unless the lane is asking the op this moment: then the lane does, as soon as the op answered. The place itself is freed
     * by the lane, which tells the op ([Op.cancelled]). Any thread.
     */
    fun cancelQueued(
        seq: Long,
        wake: LaneWake,
    ): QueuedCancel {
        val i = (seq and mask).toInt()
        while (true) {
            val w = words.loadAt(i)
            if (w ushr STATE_BITS != seq) return QueuedCancel.LaneWasFaster
            val op = ops[i]
            val bytes = bytesAt(i)
            pause.at(Interleave.CANCEL_READ)
            when (state(w)) {
                RESERVED ->
                    if (words.compareAndSetAt(i, w, word(seq, FREE))) {
                        waitsNoMore(bytes)
                        taken -= 1
                        op.released()
                        return QueuedCancel.Cancelled
                    }
                QUEUED ->
                    if (words.compareAndSetAt(i, w, word(seq, CANCELLED))) {
                        op.use = OpUse.Spent
                        pause.at(Interleave.CANCEL_WON)
                        waitsNoMore(bytes)
                        op.released()
                        // Not shelved: the lane meets it in the inbox.
                        val on = shelving.load()
                        if (on is Shelving.On) on.shelf.touch(i)
                        wake.wake()
                        return QueuedCancel.Cancelled
                    }
                ASKING ->
                    if (words.compareAndSetAt(i, w, word(seq, ASKING_CANCELLED))) {
                        op.use = OpUse.Spent
                        return QueuedCancel.Cancelled
                    }
                else -> return QueuedCancel.LaneWasFaster
            }
        }
    }

    /** An append for [seq]'s op begins ([Session.storing]). Lane only. */
    fun storing(seq: Long): StorePlace {
        val i = (seq and mask).toInt()
        val w = words.loadAt(i)
        val runs = w ushr STATE_BITS == seq && (state(w) == RAN || asked == seq)
        if (!runs) throw PlaceNotRun(Seq(seq))
        return shelf().open(i)
    }

    /** The store's answer for [place]; wakes the lane to tell the op. Any thread. */
    fun stored(
        place: StorePlace,
        how: Settlement,
        wake: LaneWake,
    ): Settle {
        val on = shelving.load()
        if (on !is Shelving.On) return Settle.Superseded
        val settle = on.shelf.settle(place, how)
        if (settle == Settle.Settled) wake.wake()
        return settle
    }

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

    /** On a link: runs every queued op, oldest first; what waited on the shelf is older than the inbox. Lane only. */
    fun drain(now: Nanos) {
        if (held.load() == Made.Not) return
        val on = shelving.load()
        if (on is Shelving.On) {
            lookAtTouched(on.shelf, now, Asking.WhatWasStored)
            on.shelf.drain { i -> runQueued(words.loadAt(i) ushr STATE_BITS, i, now) }
        }
        while (true) {
            val seq = takeInbox()
            if (seq == NOBODY) return
            runQueued(seq, (seq and mask).toInt(), now)
        }
    }

    /** How many submitted places the lane ever took from the inbox. Lane only. */
    val takenEver: Long get() = inboxHead

    /** The oldest submitted place, or [NOBODY]. */
    private fun takeInbox(): Long {
        val e = (inboxHead and mask).toInt()
        val entry = inbox.loadAt(e)
        // Empty, or a submit between its ticket and its store: that submit wakes the lane after storing.
        if (entry == 0L) return NOBODY
        inbox.storeAt(e, 0L)
        inboxHead++
        return entry - 1
    }

    private fun runQueued(
        seq: Long,
        i: Int,
        now: Nanos,
    ) {
        while (true) {
            val w = words.loadAt(i)
            if (w ushr STATE_BITS != seq) return
            when (state(w)) {
                QUEUED -> {
                    pause.at(Interleave.TAKE_READ)
                    if (words.compareAndSetAt(i, w, word(seq, RAN) or (w and ABANDONED))) {
                        takes.took(seq, TakenPlaces.RAN)
                        // The slot is this lane's until it settles the place.
                        waitsNoMore(bytesAt(i))
                        return ops[i].run(now)
                    }
                }
                CANCELLED -> {
                    takes.took(seq, TakenPlaces.GIVEN_UP)
                    return clear(seq, i, now)
                }
                else -> return
            }
        }
    }

    // ── while there is no link, on the lane ─────────────────────────────────────────────────────────────────────────

    /** How many submitted places wait in the inbox, up to the first whose submit has not stored it yet. Lane only. */
    fun ready(): Int {
        if (held.load() == Made.Not) return 0
        var n = 0
        while (n < size && inbox.loadAt(((inboxHead + n) and mask).toInt()) != 0L) n++
        return n
    }

    /** Whether an offline pass has something to do, or a time to wait for. Lane only. */
    fun waitsOffline(): Boolean {
        if (held.load() == Made.Not) return false
        if (inbox.loadAt((inboxHead and mask).toInt()) != 0L) return true
        val on = shelving.load()
        return on is Shelving.On && (on.shelf.isTouched || on.shelf.earliest != Due.NEVER)
    }

    /** No op is due before this; [Due.NEVER] when none is. Lane only. */
    fun earliestDue(): Long {
        val on = shelving.load()
        return if (on is Shelving.On) on.shelf.earliest else Due.NEVER
    }

    /**
     * No link is up: the ops whose append was settled are told and asked again, the [taking] oldest of the inbox are asked for the
     * first time, and those that are due once more. Each settles itself or stays queued, in order, for the next link. Lane only.
     */
    fun offline(
        now: Nanos,
        taking: Int,
    ) {
        if (taking == 0 && shelving.load() === Shelving.Never) return
        val shelf = shelf()
        lookAtTouched(shelf, now, Asking.WhatBecomesOfIt)
        repeat(taking) {
            val seq = takeInbox()
            if (seq == NOBODY) return@repeat
            val i = (seq and mask).toInt()
            val w = words.loadAt(i)
            if (w ushr STATE_BITS == seq && state(w) == QUEUED) {
                shelf.add(i)
                takes.took(seq, TakenPlaces.RAN)
                ask(shelf, seq, i, now, Settlement.Pending, Asking.WhatBecomesOfIt)
            } else if (w ushr STATE_BITS == seq && state(w) == CANCELLED) {
                takes.took(seq, TakenPlaces.GIVEN_UP)
                clear(seq, i, now)
            }
        }
        shelf.due(now.raw) { i -> ask(shelf, words.loadAt(i) ushr STATE_BITS, i, now, Settlement.Pending, Asking.WhatBecomesOfIt) }
    }

    private fun shelf(): Shelf {
        val on = shelving.load()
        if (on is Shelving.On) return on.shelf
        return Shelf(size).also { shelving.store(Shelving.On(it)) }
    }

    /** What the lane wants of a queued op: only to tell it what its store answered (on a link, which runs it next), or also what becomes of it. */
    private sealed interface Asking {
        object WhatWasStored : Asking

        object WhatBecomesOfIt : Asking
    }

    /** Sees to the places other threads touched: cancelled ones are freed, the ops whose append was settled are told. */
    private fun lookAtTouched(
        shelf: Shelf,
        now: Nanos,
        asking: Asking,
    ) = shelf.takeTouched { i ->
        val w = words.loadAt(i)
        val seq = w ushr STATE_BITS
        when (state(w)) {
            // One the lane has not met in the inbox yet is freed there: its entry must be gone before its slot is used again.
            CANCELLED ->
                if (shelf.holds(i)) {
                    shelf.drop(i)
                    clear(seq, i, now)
                }
            QUEUED, RAN -> {
                val place = shelf.placeAt(i)
                val how = shelf.takeSettled(i)
                if (how != Settlement.Pending) takes.stored(place, how)
                when {
                    how == Settlement.Pending -> Unit
                    state(w) == RAN -> ops[i].stored(how, now)
                    else -> ask(shelf, seq, i, now, how, asking)
                }
            }
            else -> Unit
        }
    }

    /** Asks the op queued at [seq], which nobody can cancel under its hands: a cancel that comes meanwhile is carried out after. */
    private fun ask(
        shelf: Shelf,
        seq: Long,
        i: Int,
        now: Nanos,
        stored: Settlement,
        asking: Asking,
    ) {
        while (true) {
            val w = words.loadAt(i)
            // Cancelled this moment: its canceller touches the slot, and wakes the lane.
            if (w ushr STATE_BITS != seq || state(w) != QUEUED) return takes.missed(seq)
            pause.at(Interleave.TAKE_READ)
            if (words.compareAndSetAt(i, w, word(seq, ASKING) or (w and ABANDONED))) break
        }
        val op = ops[i]
        var due = Due.Never
        asked = seq
        try {
            if (stored != Settlement.Pending) op.stored(stored, now)
            if (asking == Asking.WhatBecomesOfIt && words.loadAt(i) and ABANDONED.inv() == word(seq, ASKING)) due = op.offline(now)
        } finally {
            asked = NOBODY
        }
        while (true) {
            val w = words.loadAt(i)
            // It settled itself; its slot may be another's already.
            if (w ushr STATE_BITS != seq) return
            when (state(w)) {
                ASKING -> {
                    // Refused by a throw in a test: the place is still held, and the sweep ends it.
                    val at = ahead.of(due, now)
                    if (words.compareAndSetAt(i, w, word(seq, QUEUED) or (w and ABANDONED))) return shelf.date(i, at)
                }
                ASKING_CANCELLED -> {
                    shelf.drop(i)
                    waitsNoMore(bytesAt(i))
                    op.released()
                    words.storeAt(i, word(seq, CANCELLED))
                    return clear(seq, i, now)
                }
                else -> return
            }
        }
    }

    /** Frees a cancelled place; its op is told first, while the slot is still its own. */
    private fun clear(
        seq: Long,
        i: Int,
        now: Nanos,
    ) {
        val on = shelving.load()
        if (on is Shelving.On) on.shelf.close(i)
        // The lane may be here before the canceller marked it.
        ops[i].use = OpUse.Spent
        ops[i].cancelled(now)
        words.storeAt(i, word(seq, FREE))
        taken -= 1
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
                FREE, CANCELLED, ASKING_CANCELLED -> return Settle.AlreadySettled
                RAN, ASKING -> {
                    val op = ops[i]
                    val bytes = if (state(w) == ASKING) bytesAt(i) else 0L
                    pause.at(Interleave.SETTLE_READ)
                    leaveShelf(i)
                    if (!words.compareAndSetAt(i, w, word(seq, FREE))) continue
                    taken -= 1
                    settledEver++
                    waitsNoMore(bytes)
                    op.released()
                    if (w and ABANDONED == 0L) op.settled(outcome)
                    return Settle.Settled
                }
                else -> throw PlaceNotRun(Seq(seq))
            }
        }
    }

    private fun leaveShelf(i: Int) {
        val on = shelving.load()
        if (on !is Shelving.On) return
        on.shelf.drop(i)
        on.shelf.close(i)
    }

    /**
     * The session ended for good: no place is reserved again, every place still held is freed and its op's `ended`
     * runs (unless abandoned), and the inbox is emptied. An op cancelled and not told yet is told. Lane only, once.
     */
    fun sweep(
        end: Failure,
        now: Nanos,
    ) {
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
                leaveShelf(i)
                if (s == CANCELLED || s == ASKING_CANCELLED) {
                    // Cancelled while it was asked, and asking it threw: its memory is still held.
                    if (s == ASKING_CANCELLED) {
                        waitsNoMore(bytesAt(i))
                        op.released()
                    }
                    clear(w ushr STATE_BITS, i, now)
                    break
                }
                val bytes = if (s == RAN) 0L else bytesAt(i)
                if (!words.compareAndSetAt(i, w, word(w ushr STATE_BITS, FREE))) continue
                waitsNoMore(bytes)
                taken -= 1
                op.released()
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

        /** Given up by [cancelQueued]; the lane frees it. */
        private const val CANCELLED = 5

        /** Queued, and its op is being asked in an offline pass. */
        private const val ASKING = 6

        /** Given up while its op is being asked. */
        private const val ASKING_CANCELLED = 7
        private const val ABANDONED = 8L
        private const val NOBODY = -1L
        private const val STATE_MASK = 7L
        private const val STATE_BITS = 4
        private const val SEQ_MASK: Long = (1L shl (64 - STATE_BITS)) - 1
        private const val OPEN = 0
        private const val SEALED = 1
    }
}

/** Makes of a [Due] one that is after the pass it was answered in. */
internal fun interface Ahead {
    fun of(
        due: Due,
        now: Nanos,
    ): Due

    companion object {
        /** For a table without a session. */
        val Trusting: Ahead = Ahead { due, _ -> due }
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

        /** The lane read a queued place it is about to run or ask, and has not yet taken it. */
        const val TAKE_READ = 7

        /** A cancel read its place and has not yet decided it. */
        const val CANCEL_READ = 8

        /** A cancel won its place, and has neither given the op's memory back nor told the lane. */
        const val CANCEL_WON = 9

        val None: Interleave = Interleave { }
    }
}
