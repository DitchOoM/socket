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
    private val slots = AtomicArray(Array(size) { NothingRecorded })

    override fun add(
        at: Nanos,
        fact: Traced,
    ) {
        val ticket = tail.fetchAndAdd(1L)
        val mine = Recorded(ticket, at, fact)
        val slot = (ticket % size).toInt()
        while (true) {
            val seen = slots.loadAt(slot)
            if (seen.seq > ticket) return
            if (slots.compareAndSetAt(slot, seen, mine)) return
        }
    }

    override fun <K : Kept> recording(): Recording<K> {
        val kept = ArrayList<Recorded>(size)
        for (i in 0 until size) slots.loadAt(i).let { if (it !== NothingRecorded) kept.add(it) }
        kept.sortBy { it.seq }
        return Recording(kept, maxOf(0L, tail.load() - size), Handed.Whole)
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
    private val sink: RecordingSink,
    private val fullWhy: CutWhy,
    private val worker: () -> RecorderWorker = { RecorderWorker.None },
) : Slots {
    private val sequences = AtomicLongArray(size).also { for (i in 0 until size) it.storeAt(i, i.toLong()) }
    private val slots = AtomicArray(Array(size) { NothingRecorded })
    private val tail = AtomicLong(0L)
    private val taken = AtomicLong(0L)
    private val draining = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)
    private val closed = AtomicReference<Closed>(Closed.Open)
    private val hands = sink !== RecordingSink.None

    /** The next ticket to hand on; only the drain that holds [draining] writes it. */
    private var head = 0L

    private sealed interface Closed {
        object Open : Closed

        object Finished : Closed

        class Cut(
            val at: Handed.CutAt,
        ) : Closed
    }

    override fun add(
        at: Nanos,
        fact: Traced,
    ) {
        if (closed.load() !== Closed.Open) return
        while (true) {
            val ticket = tail.load()
            val slot = (ticket % size).toInt()
            val sequence = sequences.loadAt(slot)
            when {
                sequence == ticket ->
                    if (tail.compareAndSet(ticket, ticket + 1)) {
                        slots.storeAt(slot, Recorded(ticket, at, fact))
                        sequences.storeAt(slot, ticket + 1)
                        if (hands && (ticket + 1) % partSize == 0L) wake()
                        return
                    }
                sequence < ticket -> {
                    closed.compareAndSet(Closed.Open, Closed.Cut(Handed.CutAt(at, fullWhy)))
                    return
                }
                else -> Unit
            }
        }
    }

    override fun <K : Kept> recording(): Recording<K> {
        val kept = ArrayList<Recorded>()
        val first = if (hands) taken.load() else 0L
        var ticket = first
        while (ticket < first + size) {
            val slot = (ticket % size).toInt()
            if (sequences.loadAt(slot) != ticket + 1) break
            val fact = slots.loadAt(slot)
            if (fact.seq != ticket) break
            kept.add(fact)
            ticket++
        }
        return Recording(kept, 0L, handed())
    }

    override fun end(): Handed {
        closed.compareAndSet(Closed.Open, Closed.Finished)
        if (hands) wake()
        return handed()
    }

    private fun handed(): Handed =
        when (val now = closed.load()) {
            is Closed.Cut -> now.at
            Closed.Open, Closed.Finished -> Handed.Whole
        }

    /** Starts the hand-over when a worker is set and none runs. */
    private fun wake() {
        val start = worker()
        if (start === RecorderWorker.None) return
        if (draining.load() || !draining.compareAndSet(false, true)) return
        start.run { drain() }
    }

    /** Hands on what is published, in order, until nothing is. Only the job [wake] started runs it; one at a time. */
    private fun drain() {
        try {
            while (!sinkFailed()) {
                val part = ArrayList<Recorded>()
                while (part.size < size && published()) part.add(take())
                if (part.isEmpty()) break
                try {
                    sink.take(part)
                } catch (e: Throwable) {
                    failed.store(true)
                    closed.compareAndSet(Closed.Open, Closed.Cut(Handed.CutAt(part.first().at, CutWhy.SinkFailed(e))))
                    break
                }
            }
        } finally {
            draining.store(false)
            // A fact published after the last look but before the store above, or the end asked for while this ran.
            if (!sinkFailed() && published() && (closed.load() !== Closed.Open || fullPart())) wake()
        }
    }

    private fun sinkFailed(): Boolean = failed.load()

    private fun published(): Boolean = sequences.loadAt((head % size).toInt()) == head + 1

    private fun fullPart(): Boolean = sequences.loadAt(((head + partSize - 1) % size).toInt()) == head + partSize

    private fun take(): Recorded {
        val slot = (head % size).toInt()
        val fact = slots.exchangeAt(slot, NothingRecorded)
        sequences.storeAt(slot, head + size)
        head++
        taken.store(head)
        return fact
    }
}

/** What a free slot holds. Its ticket is below every real one, so a store never mistakes it for a newer fact. */
private val NothingRecorded: Recorded = Recorded(-1L, Nanos(0L), NothingFact)

private object NothingFact : TraceFact() {
    override val at: Where get() = Where.Delivery

    override fun write(out: FactWriter) = Unit
}
