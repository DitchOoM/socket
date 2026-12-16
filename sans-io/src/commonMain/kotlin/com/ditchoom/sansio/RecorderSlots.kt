package com.ditchoom.sansio

import kotlin.concurrent.atomics.AtomicArray
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicLongArray
import kotlin.concurrent.atomics.AtomicReference

/**
 * The last [size] facts ([WhenFull.DropOldest]). A fact takes the next ticket and stores itself in slot `ticket % size`
 * unless a later ticket is already there: a slow writer never puts an old fact over a newer one. One atomic increment and
 * one compare-and-set; nothing waits.
 */
internal class LatestSlots(
    private val size: Int,
) : Slots {
    private val tail = AtomicLong(0L)
    private val slots = AtomicArray(arrayOfNulls<Recorded>(size))

    override fun add(
        at: Nanos,
        fact: Traced,
    ) {
        val ticket = tail.fetchAndAdd(1L)
        val mine = Recorded(ticket, at, fact)
        val slot = (ticket % size).toInt()
        while (true) {
            val seen = slots.loadAt(slot)
            if (seen != null && seen.seq > ticket) return
            if (slots.compareAndSetAt(slot, seen, mine)) return
        }
    }

    override fun <K : Kept> recording(): Recording<K> {
        val kept = ArrayList<Recorded>(size)
        for (i in 0 until size) slots.loadAt(i)?.let { kept.add(it) }
        kept.sortBy { it.seq }
        return Recording(kept, maxOf(0L, tail.load() - size), null)
    }

    override fun end(): Handed = Handed.Whole
}

/**
 * The start, in order ([WhenFull.Stop], with no sink), or everything, handed on ([WhenFull.HandOver]): Vyukov's bounded
 * queue, as [ObserverLane]'s. A fact that finds no free slot ends the recording for good, at its time, for [fullWhy]; later
 * facts cost one load. With a [sink], every [partSize] facts a worker is started to hand on what is published, in order,
 * and what it throws ends the recording.
 */
internal class Ordered(
    private val size: Int,
    private val partSize: Int,
    private val sink: RecordingSink?,
    private val fullWhy: CutWhy,
    private val worker: () -> RecorderWorker? = { null },
) : Slots {
    private val sequences = AtomicLongArray(size).also { for (i in 0 until size) it.storeAt(i, i.toLong()) }
    private val slots = AtomicArray(arrayOfNulls<Recorded>(size))
    private val tail = AtomicLong(0L)
    private val taken = AtomicLong(0L)
    private val draining = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val closed = AtomicReference<Closed?>(null)

    /** The next ticket to hand on; only the drain that holds [draining] writes it. */
    private var head = 0L

    private sealed interface Closed {
        object Finished : Closed

        class Cut(
            val at: Handed.CutAt,
        ) : Closed
    }

    override fun add(
        at: Nanos,
        fact: Traced,
    ) {
        if (closed.load() != null) return
        while (true) {
            val ticket = tail.load()
            val slot = (ticket % size).toInt()
            val sequence = sequences.loadAt(slot)
            when {
                sequence == ticket ->
                    if (tail.compareAndSet(ticket, ticket + 1)) {
                        slots.storeAt(slot, Recorded(ticket, at, fact))
                        sequences.storeAt(slot, ticket + 1)
                        if (sink != null && (ticket + 1) % partSize == 0L) wake()
                        return
                    }
                sequence < ticket -> {
                    closed.compareAndSet(null, Closed.Cut(Handed.CutAt(at, fullWhy)))
                    return
                }
                else -> Unit
            }
        }
    }

    override fun <K : Kept> recording(): Recording<K> {
        val kept = ArrayList<Recorded>()
        val first = if (sink == null) 0L else taken.load()
        var ticket = first
        while (ticket < first + size) {
            val slot = (ticket % size).toInt()
            if (sequences.loadAt(slot) != ticket + 1) break
            val fact = slots.loadAt(slot) ?: break
            if (fact.seq != ticket) break
            kept.add(fact)
            ticket++
        }
        return Recording(kept, 0L, (closed.load() as? Closed.Cut)?.at)
    }

    override fun end(): Handed {
        closed.compareAndSet(null, Closed.Finished)
        if (sink != null) wake()
        return when (val now = closed.load()) {
            is Closed.Cut -> now.at
            else -> Handed.Whole
        }
    }

    /** Starts the hand-over when a worker is set and none runs. */
    private fun wake() {
        val start = worker() ?: return
        if (draining.load() || !draining.compareAndSet(false, true)) return
        start.run { drain() }
    }

    /** Hands on what is published, in order, until nothing is. Only the job [wake] started runs it; one at a time. */
    private fun drain() {
        val to = sink ?: return
        try {
            while (!sinkFailed()) {
                val part = ArrayList<Recorded>()
                while (part.size < size && published()) part.add(take())
                if (part.isEmpty()) break
                try {
                    to.take(part)
                } catch (e: Throwable) {
                    failed.store(true)
                    closed.compareAndSet(null, Closed.Cut(Handed.CutAt(part.first().at, CutWhy.SinkFailed(e))))
                    break
                }
            }
        } finally {
            draining.store(false)
            // A fact published after the last look but before the store above, or the end asked for while this ran.
            if (!sinkFailed() && published() && (closed.load() != null || fullPart())) wake()
        }
    }

    private fun sinkFailed(): Boolean = failed.load()

    private fun published(): Boolean = sequences.loadAt((head % size).toInt()) == head + 1

    private fun fullPart(): Boolean = sequences.loadAt(((head + partSize - 1) % size).toInt()) == head + partSize

    private fun take(): Recorded {
        val slot = (head % size).toInt()
        val fact = slots.exchangeAt(slot, null) ?: error("a published slot was empty")
        sequences.storeAt(slot, head + size)
        head++
        taken.store(head)
        return fact
    }
}
