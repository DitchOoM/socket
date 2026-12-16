package com.ditchoom.sansio

import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.incrementAndFetch

/**
 * Starts a job that calls [ObserverLane.drain] off the calling thread: never inline in the offering call, never on a
 * connection's loop, never on a main thread. What the drain throws must reach that job's thread's uncaught route.
 */
@ExperimentalSansIoApi
public fun interface DrainStart {
    public fun start(lane: ObserverLane)
}

/**
 * One observer's delivery: a bounded multi-producer ring that any thread [offer]s to without a lock or a wait, and one
 * drain at a time that hands each event to [observer] in offer order. The ring is made at the first offer, so a lane
 * that never sees an event costs nothing. When it is full the newest event is dropped and counted; the next delivery is
 * [Dropped] with the count. What [observer] throws leaves [drain] as it is: the lane stays, and a drain is started again
 * for what is still queued.
 *
 * Lock-free: an offer is one compare-and-set to claim a slot, one store to publish it, and one compare-and-set to start
 * a drain when none runs.
 */
@ExperimentalSansIoApi
public class ObserverLane(
    public val observer: Observer,
    private val drains: DrainStart,
    /** Slots in the ring, rounded up to a power of two. */
    capacity: Int = DEFAULT_CAPACITY,
    /** What also keeps every fact offered here that its layers cover; [Trace.Off] keeps none. */
    public val trace: Trace = Trace.Off,
) {
    private val size: Int = 1 shl (Int.SIZE_BITS - (maxOf(capacity, 2) - 1).countLeadingZeroBits())
    private val made = AtomicReference<RingState>(RingState.Unmade)

    /** Any thread, never blocks: queues [event] for [observer], or counts it dropped when the ring is full. */
    public fun offer(event: Fact) {
        trace.keep(event)
        if (observer === Observer.None) return
        val ring = ring()
        if (!ring.put(event)) ring.dropped.incrementAndFetch()
        wake(ring)
    }

    /**
     * Delivers what is queued, [Dropped] first when events were dropped, until the ring is empty. Called only by the job
     * [DrainStart] started; one runs at a time.
     */
    public fun drain() {
        when (val now = made.load()) {
            is Ring -> drain(now)
            RingState.Unmade -> Unit
        }
    }

    private fun drain(ring: Ring) {
        try {
            while (true) {
                val lost = ring.dropped.exchange(0L)
                if (lost != 0L) observer.seen(Dropped(lost))
                if (!ring.published()) break
                observer.seen(ring.take())
            }
        } finally {
            ring.draining.store(false)
            // An event published after the last look but before the store above found the drain still running.
            if (ring.ready()) wake(ring)
        }
    }

    private fun wake(ring: Ring) {
        if (!ring.draining.load() && ring.draining.compareAndSet(false, true)) drains.start(this)
    }

    private fun ring(): Ring {
        when (val now = made.load()) {
            is Ring -> return now
            RingState.Unmade -> Unit
        }
        val fresh = Ring(size)
        return if (made.compareAndSet(RingState.Unmade, fresh)) fresh else made.load() as Ring
    }

    override fun toString(): String = "ObserverLane($observer)"

    public companion object {
        /** 1,024 slots: about 4 to 8 KB once made. */
        public const val DEFAULT_CAPACITY: Int = 1024
    }
}

private sealed interface RingState {
    object Unmade : RingState
}

/**
 * Vyukov's bounded queue: slot `i` holds sequence `n` when it is free for the producer of ticket `n`, and `n + 1` once
 * that producer published into it. The consumer is one drain at a time ([draining]).
 */
@ExperimentalSansIoApi
private class Ring(
    private val size: Int,
) : RingState {
    private val mask = (size - 1).toLong()
    private val sequences = AtomicLongArray(size).also { for (i in 0 until size) it.storeAt(i, i.toLong()) }

    /** What a slot holds is read only while its sequence says it is published; a free one holds [Vacant]. */
    private val slots = AtomicArray(Array<Observed>(size) { Vacant })
    private val tail = AtomicLong(0L)

    /** The next ticket to deliver; only the drain that holds [draining] reads or writes it. */
    private var head = 0L

    val dropped = AtomicLong(0L)
    val draining = AtomicBoolean(false)

    /** Publishes [event]; false when the ring is full. */
    fun put(event: Fact): Boolean {
        while (true) {
            val ticket = tail.load()
            val at = (ticket and mask).toInt()
            val sequence = sequences.loadAt(at)
            when {
                sequence == ticket ->
                    if (tail.compareAndSet(ticket, ticket + 1)) {
                        slots.storeAt(at, event)
                        sequences.storeAt(at, ticket + 1)
                        return true
                    }
                sequence < ticket -> return false
                else -> Unit
            }
        }
    }

    /** Whether the next event to deliver is published. Drain only. */
    fun published(): Boolean = sequences.loadAt((head and mask).toInt()) == head + 1

    /** The next event, once [published]; its slot is free for the producer one lap on. Drain only. */
    fun take(): Observed {
        val at = (head and mask).toInt()
        val event = slots.exchangeAt(at, Vacant)
        sequences.storeAt(at, head + size)
        head++
        return event
    }

    /** Whether a drain has something to deliver. */
    fun ready(): Boolean = dropped.load() != 0L || published()
}

/** What a free slot holds, so a delivered event is not kept alive by the ring. Never delivered: a slot's sequence says. */
@ExperimentalSansIoApi
private object Vacant : Fact() {
    override val level: Level get() = Level.Info
    override val at: Where get() = Where.Delivery

    override fun write(out: FactWriter) = Unit
}
