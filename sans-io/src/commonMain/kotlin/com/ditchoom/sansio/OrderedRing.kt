package com.ditchoom.sansio

import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.AtomicReference
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * One place in an [OrderedRing], numbered in arrival order. The number is also the place's generation: the ring slot
 * is `raw & mask`, and a slot answers only to the number it was last reserved under, so a stale holder can never
 * settle the place's next occupant. Kept as [raw] (in a session store, say) and rebuilt, it still names only its own
 * place: any other number answers [Settle.Superseded].
 */
@ExperimentalSansIoApi
@JvmInline
public value class Seq(
    public val raw: Long,
)

/** How a handler finished with its place. An open set: a later release may add settlements (a `Failed`, say). */
@ExperimentalSansIoApi
@JvmInline
public value class Settlement private constructor(
    public val raw: Int,
) {
    override fun toString(): String =
        when (this) {
            Done -> "Done"
            Abandoned -> "Abandoned"
            else -> "Pending"
        }

    public companion object {
        /** Handled: the protocol emits its in-order effect (an ack, a commit). */
        public val Done: Settlement = Settlement(0)

        /** Given up (cancelled or failed): the protocol decides what that means; the ring only keeps it in order. */
        public val Abandoned: Settlement = Settlement(1)

        /** Not settled: what the lane's internal look at an open head answers. Never handed to a caller. */
        @PublishedApi internal val Pending: Settlement = Settlement(-1)
    }
}

/** What a place held when [OrderedRing.reset] dropped it. An open set. */
@ExperimentalSansIoApi
@JvmInline
public value class Unretired private constructor(
    public val raw: Int,
) {
    override fun toString(): String =
        when (this) {
            Open -> "Open"
            Done -> "Done"
            else -> "Abandoned"
        }

    public companion object {
        /** Reserved and not settled. */
        public val Open: Unretired = Unretired(0)

        /** Settled [Settlement.Done], not yet retired. */
        public val Done: Unretired = Unretired(1)

        /** Settled [Settlement.Abandoned], not yet retired. */
        public val Abandoned: Unretired = Unretired(2)
    }
}

/** The answer to [OrderedRing.settle]. No answer is an exception. An open set. */
@ExperimentalSansIoApi
@JvmInline
public value class Settle private constructor(
    public val raw: Int,
) {
    /** Nothing changed: this holder no longer has a place to settle ([AlreadySettled] or [Superseded]). */
    public val isGone: Boolean get() = this != Settled

    override fun toString(): String =
        when (this) {
            Settled -> "Settled"
            AlreadySettled -> "AlreadySettled"
            else -> "Superseded"
        }

    public companion object {
        /** Settled. If the lane had stopped at this place, the ring has called [LaneWake.wake]. */
        public val Settled: Settle = Settle(0)

        /** The place was settled before, by this holder or another. */
        public val AlreadySettled: Settle = Settle(1)

        /** The place was dropped by [OrderedRing.reset], retired and reserved again under a later number, or never reserved. */
        public val Superseded: Settle = Settle(2)
    }
}

/**
 * Called by [OrderedRing.settle], on the settling thread, when the lane may have stopped at the place just settled: the
 * lane should [OrderedRing.retire] soon. A wake can be spurious; a needed one is never skipped. Must not block. A ring made with a
 * session's `laneWake` also has each settle of its places recorded ([MessageHandled]) in the turn that saw it, so a replay's turn sees it too.
 */
@ExperimentalSansIoApi
public fun interface LaneWake {
    public fun wake()
}

/** An [OrderedRing] capacity outside `1..`[OrderedRing.MAX_CAPACITY]. */
@ExperimentalSansIoApi
public class CapacityOutOfRange(
    public val capacity: Int,
) : IllegalArgumentException()

/**
 * Ordered completion: places are reserved in arrival order on one lane, settled from any thread in any order, and
 * retired by the lane strictly in reservation order, one contiguous settled run per [retire].
 *
 * The lane is one confined context (a session's turn, one coroutine, one thread): [reserve], [retire], [reset] and [lag]
 * are called only from it. [settle] is called from anywhere. Each place carries a `Long` payload set at reservation (a
 * packet id, an offset) and handed back at retirement; results stay outside the ring.
 *
 * Lock-free: a settle is one compare-and-set on its slot plus one read of the published head; the lane is the only
 * writer of the head. Nothing allocates after construction.
 *
 * @throws CapacityOutOfRange when the capacity is outside `1..`[MAX_CAPACITY].
 */
@ExperimentalSansIoApi
@MustUseReturnValues
@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
public class OrderedRing internal constructor(
    capacity: Int,
    private val wake: LaneWake,
    first: Long,
) {
    public constructor(capacity: Int, wake: LaneWake) : this(capacity, wake, 0L)

    /** At most this many places are unretired at once. */
    public val capacity: Int = capacity

    private val limit: Long = capacity.toLong()

    private val mask: Long

    /** Per slot: `seq shl 3 or state`. */
    private val words: AtomicLongArray get() = slots().words

    private val payloads: LongArray get() = slots().payloads
    private val reservedAt: LongArray get() = slots().reservedAt

    /** The slots' memory: made by the first use, so a ring nobody reserved in holds none of it. */
    private class Slots(
        val words: AtomicLongArray,
        val payloads: LongArray,
        val reservedAt: LongArray,
    )

    private val size: Int
    private val first: Long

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
        val start = first
        val made =
            Slots(
                AtomicLongArray(size) { i -> word((start - size + ((i - start) and mask)) and SEQ_MASK, NEVER) },
                LongArray(size),
                LongArray(size),
            )
        held.compareAndSet(Made.Not, Made.Yes(made)).let { }
        return (held.load() as Made.Yes).slots
    }

    /** Whether this ring gave out place [seq], held or not. Any thread; exact on the lane. */
    internal fun hasPlaced(seq: Seq): Boolean {
        val since = (seq.raw - first) and SEQ_MASK
        return since < ((next - first) and SEQ_MASK)
    }

    /** The oldest unretired number as settlers see it; written only by the lane. */
    private val head: AtomicLong

    /** Where the settling of a place is told as the lane sees it: the session's recording, when the ring was made with its wake. */
    private val keeper: RingKeeper

    // Lane-confined.
    private var retired: Long
    private var published: Long
    private var next: Long

    /** One past the last place told to [keeper] as settled. */
    private var sightedNext: Long = 0L

    init {
        if (capacity !in 1..MAX_CAPACITY) throw CapacityOutOfRange(capacity)
        size = 1 shl (Int.SIZE_BITS - (capacity - 1).countLeadingZeroBits())
        mask = (size - 1).toLong()
        val start = first and SEQ_MASK
        this.first = start
        head = AtomicLong(start)
        retired = start
        published = start
        next = start
        keeper = if (wake is SessionWake) RingKeeper.Of(wake.session, wake.session.ringMade(this)) else RingKeeper.None
    }

    /**
     * Reserves the next place for [payload], reserved at [now]: [reserved] gets its [Seq]. When [capacity] places are
     * unretired nothing is reserved and [full] answers; each protocol maps that (a peer over its announced window, or
     * stop reading). Lane only.
     */
    public inline fun <R> reserve(
        payload: Long,
        now: Nanos,
        full: () -> R,
        reserved: (Seq) -> R,
    ): R {
        val seq = reserveOrFull(payload, now)
        return if (seq == FULL) full() else reserved(Seq(seq))
    }

    /**
     * Settles [seq]'s place from any thread: one compare-and-set, then a read of the head the lane published. When
     * that head is this place the lane may have stopped at it, so the ring calls [LaneWake.wake].
     */
    public fun settle(
        seq: Seq,
        how: Settlement,
    ): Settle {
        val s = seq.raw
        val i = (s and mask).toInt()
        val open = word(s, OPEN)
        val settled = word(s, if (how == Settlement.Done) DONE else ABANDONED)
        while (true) {
            if (words.compareAndSetAt(i, open, settled)) {
                if (head.load() == s) wake.wake()
                return Settle.Settled
            }
            val seen = words.loadAt(i)
            if (seen ushr STATE_BITS != s) return superseded(seq, how)
            when ((seen and STATE_MASK).toInt()) {
                OPEN -> continue
                RESET, NEVER -> return superseded(seq, how)
                else -> return Settle.AlreadySettled
            }
        }
    }

    /** No lane will see it: a protocol that looks after such places learns of it in a replay from here. */
    private fun superseded(
        seq: Seq,
        how: Settlement,
    ): Settle {
        if (keeper !== RingKeeper.None) keeper.settled(seq, how)
        return Settle.Superseded
    }

    /** The lane saw how the head was settled: told once a place, in the turn that saw it. */
    private fun sighted(how: Settlement) {
        if (keeper === RingKeeper.None || sightedNext == retired + 1) return
        sightedNext = retired + 1
        keeper.settled(Seq(retired), how)
    }

    /**
     * Retires the contiguous settled run at the head, oldest first, calling [each] with its payload and settlement;
     * returns how many. A place is retired after [each] returns, so a throw from [each] leaves it at the head. Lane
     * only.
     */
    @IgnorableReturnValue
    public inline fun retire(each: (payload: Long, how: Settlement) -> Unit): Int {
        var n = 0
        while (true) {
            val how = settledHead()
            if (how == Settlement.Pending) return n
            each(headPayload(), how)
            advanceHead()
            n++
        }
    }

    /**
     * Drops every unretired place, oldest first, calling [each] with its payload and what it held; returns how many.
     * Use it when the session's link is replaced: a later [settle] of a dropped place answers [Settle.Superseded] and
     * touches nothing on the ring. Each place is decided once against a settle racing the reset: settled first, it is
     * reported settled and the settle answers [Settle.Settled]; dropped first, it is reported [Unretired.Open] and the
     * settle answers [Settle.Superseded]. Reservation continues with the next number. Lane only.
     */
    @IgnorableReturnValue
    public inline fun reset(each: (payload: Long, was: Unretired) -> Unit): Int {
        var n = 0
        while (hasUnretired()) {
            val was = dropHead()
            each(headPayload(), was)
            advanceHead()
            n++
        }
        publishHead()
        return n
    }

    /**
     * How far retirement is behind arrivals: [none] when every place is retired, otherwise [behind] with how many places
     * are unretired and how long the oldest has waited at [now]. Allocates nothing. Lane only.
     */
    public inline fun <R> lag(
        now: Nanos,
        none: () -> R,
        behind: (unretired: Int, oldest: Duration) -> R,
    ): R {
        val unretired = unretiredCount()
        return if (unretired == 0) none() else behind(unretired, (now.raw - oldestReservedAt()).nanoseconds)
    }

    @PublishedApi
    internal fun unretiredCount(): Int = ((next - retired) and SEQ_MASK).toInt()

    @PublishedApi
    internal fun oldestReservedAt(): Long = reservedAt[(retired and mask).toInt()]

    @PublishedApi
    internal fun reserveOrFull(
        payload: Long,
        now: Nanos,
    ): Long {
        val s = next
        if (((s - retired) and SEQ_MASK) == limit) return FULL
        val i = (s and mask).toInt()
        payloads[i] = payload
        reservedAt[i] = now.raw
        words.storeReleaseAt(i, word(s, OPEN))
        next = (s + 1) and SEQ_MASK
        return s
    }

    /**
     * How the head was settled, or [Settlement.Pending] when it is open or there is none; before answering open it
     * publishes the head and looks once more, so a settle cannot be missed.
     */
    @PublishedApi
    internal fun settledHead(): Settlement {
        if (retired == next) {
            publishHead()
            return Settlement.Pending
        }
        val i = (retired and mask).toInt()
        var state = (words.loadAt(i) and STATE_MASK).toInt()
        if (state == OPEN && retired != published) {
            publishHead()
            state = (words.loadAt(i) and STATE_MASK).toInt()
        }
        return when (state) {
            OPEN -> Settlement.Pending
            DONE -> Settlement.Done.also { sighted(it) }
            else -> Settlement.Abandoned.also { sighted(it) }
        }
    }

    @PublishedApi
    internal fun headPayload(): Long = payloads[(retired and mask).toInt()]

    @PublishedApi
    internal fun hasUnretired(): Boolean = retired != next

    /** Drops the head and answers what it held. */
    @PublishedApi
    internal fun dropHead(): Unretired =
        when ((words.exchangeAt((retired and mask).toInt(), word(retired, RESET)) and STATE_MASK).toInt()) {
            OPEN -> Unretired.Open
            DONE -> Unretired.Done.also { sighted(Settlement.Done) }
            else -> Unretired.Abandoned.also { sighted(Settlement.Abandoned) }
        }

    @PublishedApi
    internal fun advanceHead() {
        retired = (retired + 1) and SEQ_MASK
    }

    private fun word(
        seq: Long,
        state: Int,
    ): Long = seq shl STATE_BITS or state.toLong()

    @PublishedApi
    internal fun publishHead() {
        if (published == retired) return
        published = retired
        head.store(retired)
    }

    public companion object {
        /** The largest capacity, 2^24 places. */
        public const val MAX_CAPACITY: Int = 1 shl 24

        @PublishedApi internal const val FULL: Long = -1L

        private const val OPEN: Int = 1
        private const val DONE: Int = 2
        private const val ABANDONED: Int = 3

        internal const val STATE_BITS = 3
        internal const val SEQ_MASK: Long = (1L shl (64 - STATE_BITS)) - 1
        private const val STATE_MASK = (1L shl STATE_BITS) - 1
        private const val NEVER = 0
        private const val RESET = 4
    }
}

/** What an [OrderedRing] tells about each settle: as the lane sees it, or at once for a place the ring does not hold any more. */
internal sealed interface RingKeeper {
    fun settled(
        seq: Seq,
        how: Settlement,
    )

    object None : RingKeeper {
        override fun settled(
            seq: Seq,
            how: Settlement,
        ) = Unit
    }

    class Of(
        private val session: Session,
        private val number: Int,
    ) : RingKeeper {
        override fun settled(
            seq: Seq,
            how: Settlement,
        ) = session.ringSettled(number, seq, how)
    }
}

/**
 * Runs [handle] and settles [seq] by how it ended: [Settlement.Done] when it returns, [Settlement.Abandoned] when it
 * throws (cancellation included), and rethrows. A place already settled or dropped is left as it is.
 */
@ExperimentalSansIoApi
@Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops a Settle on purpose: a place already gone is left as it is
public inline fun <T> OrderedRing.settleAfter(
    seq: Seq,
    handle: () -> T,
): T {
    val result =
        try {
            handle()
        } catch (e: Throwable) {
            val _ = settle(seq, Settlement.Abandoned)
            throw e
        }
    val _ = settle(seq, Settlement.Done)
    return result
}
