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

    private val dropped = AtomicBoolean(false)

    override fun add(
        at: Nanos,
        fact: Observed,
    ) {
        // The last facts are for reading, never for replay: a fact that holds bytes is not kept, and gives them back at once.
        if (fact is HoldsBytes || dropped.load()) {
            giveBack(fact)
            return
        }
        val ticket = tail.fetchAndAdd(1L)
        val mine = Recorded(ticket, at, fact)
        val slot = (ticket % size).toInt()
        while (true) {
            val seen = slots.loadAt(slot)
            if (seen.seq > ticket) return
            if (slots.compareAndSetAt(slot, seen, mine)) return
        }
    }

    override fun admits(bytes: Int): Boolean = bytes == 0 && !dropped.load()

    override fun refuse(
        at: Nanos,
        bytes: Int,
    ) = Unit

    override fun cut(at: Nanos) = Unit

    override fun charge(bytes: Long): Boolean = false

    override fun refund(bytes: Long) = Unit

    override fun used(): Long = minOf(tail.load(), size.toLong()) * Recorder.ENTRY_BYTES

    override fun drop() {
        dropped.store(true)
        for (i in 0 until size) slots.exchangeAt(i, NothingRecorded).let { }
    }

    override fun <K : Kept> recording(lacks: Lacks): Recording<K> {
        val kept = ArrayList<Recorded<Observed>>(size)
        for (i in 0 until size) slots.loadAt(i).let { if (it !== NothingRecorded) kept.add(it) }
        kept.sortBy { it.seq }
        return Recording(kept, maxOf(0L, tail.load() - size), handed(), lacks)
    }

    override fun end(): Handed = handed()

    private fun handed(): Handed = if (dropped.load()) Handed.CutAt(Nanos(0L), CutWhy.Released) else Handed.Whole
}

/**
 * The start, in order ([WhenFull.Stop], with no sink), or everything, handed on ([WhenFull.HandOver]): Vyukov's bounded
 * queue, as [ObserverLane]'s. A fact that finds no free slot ends the recording for good, at its time, for [fullWhy]; later
 * facts cost one load. With a [sink], every [partSize] facts a worker is started to hand on what is published, in order,
 * and what it throws ends the recording.
 */
internal class Ordered(
    private val size: Int,
    private val budget: Long,
    private val partSize: Int,
    private val sink: RecordingSink,
    private val fullWhy: CutWhy,
    private val counts: Counts,
    lostBefore: Lost,
    private val worker: () -> RecorderWorker = { RecorderWorker.None },
) : Slots {
    private val sequences = AtomicLongArray(size).also { for (i in 0 until size) it.storeAt(i, i.toLong()) }
    private val slots = AtomicArray(Array(size) { NothingRecorded })
    private val tail = AtomicLong(0L)
    private val taken = AtomicLong(0L)
    private val draining = AtomicBoolean(false)
    private val failed = AtomicBoolean(false)

    /** What the budget counts now: each fact kept ([Recorder.ENTRY_BYTES]) and the bytes it holds; taken before a fact is stored. */
    private val spent = AtomicLong(0L)
    private val closed = AtomicReference<Closed>(Closed.Open)

    /** What was told after the cut. */
    private val lostFacts = AtomicLong(lostBefore.facts)
    private val lostBytes = AtomicLong(lostBefore.bytes)
    private val hands = sink !== RecordingSink.None

    /** The next ticket to hand on; only the drain that holds [draining] writes it. */
    private var head = 0L

    private sealed interface Closed {
        object Open : Closed

        object Finished : Closed

        /** Everything kept was given back ([Recorder.release]). */
        object Dropped : Closed

        class Cut(
            val time: Nanos,
            val why: CutWhy,
        ) : Closed
    }

    override fun add(
        at: Nanos,
        fact: Observed,
    ) {
        if (closed.load() !== Closed.Open) {
            lose(fact)
            return
        }
        val cost = costOf(fact)
        if (!spend(cost)) {
            closed.compareAndSet(Closed.Open, Closed.Cut(at, fullWhy)).let { }
            lose(fact)
            return
        }
        while (true) {
            val ticket = tail.load()
            val slot = (ticket % size).toInt()
            val sequence = sequences.loadAt(slot)
            when {
                sequence == ticket ->
                    if (tail.compareAndSet(ticket, ticket + 1)) {
                        slots.storeAt(slot, Recorded(ticket, at, fact))
                        sequences.storeAt(slot, ticket + 1)
                        // Released while this was storing: the sweep may have passed this slot, so this fact gives itself back.
                        if (closed.load() === Closed.Dropped) giveBackStored(slot)
                        if (hands && (ticket + 1) % partSize == 0L) wake()
                        return
                    }
                sequence < ticket -> {
                    spent.addAndFetch(-cost).let { }
                    closed.compareAndSet(Closed.Open, Closed.Cut(at, fullWhy)).let { }
                    lose(fact)
                    return
                }
                else -> Unit
            }
        }
    }

    /** What a fact costs in the budget: its entry, and the bytes it holds. */
    private fun costOf(fact: Observed): Long = Recorder.ENTRY_BYTES + if (fact is HoldsBytes) counts.of(fact) else 0L

    /** Takes [cost] from the budget when it fits: one compare-and-set loop, nothing waits. */
    private fun spend(cost: Long): Boolean {
        while (true) {
            val now = spent.load()
            if (now + cost > budget) return false
            if (spent.compareAndSet(now, now + cost)) return true
        }
    }

    private fun giveBackStored(slot: Int) {
        val fact = slots.exchangeAt(slot, NothingRecorded)
        if (fact !== NothingRecorded) {
            spent.addAndFetch(-costOf(fact.fact)).let { }
            giveBack(fact.fact)
        }
    }

    override fun refuse(
        at: Nanos,
        bytes: Int,
    ) {
        // One load first: no Cut is built to lose the race for a recording that was cut already.
        if (closed.load() === Closed.Open) cut(at)
        lose(bytes.toLong())
    }

    override fun cut(at: Nanos) {
        closed.compareAndSet(Closed.Open, Closed.Cut(at, fullWhy)).let { }
    }

    /** [fact] came after the cut (or is it): it is counted, and gives its bytes back. */
    private fun lose(fact: Observed) {
        lose(if (fact is HoldsBytes) fact.held.inWholeBytes else 0L)
        giveBack(fact)
    }

    private fun lose(bytes: Long) {
        if (closed.load() !is Closed.Cut) return
        lostFacts.fetchAndAdd(1L).let { }
        if (bytes > 0) lostBytes.fetchAndAdd(bytes).let { }
    }

    override fun charge(bytes: Long): Boolean = spend(bytes)

    override fun refund(bytes: Long) {
        spent.fetchAndAdd(-bytes).let { }
    }

    override fun admits(bytes: Int): Boolean = closed.load() === Closed.Open && spent.load() + Recorder.ENTRY_BYTES + bytes <= budget

    override fun used(): Long = spent.load()

    override fun drop() {
        closed.store(Closed.Dropped)
        for (i in 0 until size) giveBackStored(i)
    }

    override fun <K : Kept> recording(lacks: Lacks): Recording<K> {
        val kept = ArrayList<Recorded<Observed>>()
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
        return Recording(kept, 0L, handed(), lacks)
    }

    override fun end(): Handed {
        closed.compareAndSet(Closed.Open, Closed.Finished).let { }
        if (hands) wake()
        return handed()
    }

    private fun handed(): Handed =
        when (val now = closed.load()) {
            is Closed.Cut -> Handed.CutAt(now.time, now.why, Lost(lostFacts.load(), lostBytes.load()))
            Closed.Dropped -> Handed.CutAt(Nanos(0L), CutWhy.Released)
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
                val part = ArrayList<Recorded<Observed>>()
                while (part.size < size && published()) part.add(take())
                if (part.isEmpty()) break
                try {
                    sink.take(part)
                } catch (e: Throwable) {
                    failed.store(true)
                    closed.compareAndSet(Closed.Open, Closed.Cut(part.first().at, CutWhy.SinkFailed(e))).let { }
                    break
                } finally {
                    // The sink has returned (or thrown): what it did not copy is gone, and the memory is the budget's again.
                    for (kept in part) {
                        spent.addAndFetch(-costOf(kept.fact)).let { }
                        giveBack(kept.fact)
                    }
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

    private fun take(): Recorded<Observed> {
        val slot = (head % size).toInt()
        val fact = slots.exchangeAt(slot, NothingRecorded)
        sequences.storeAt(slot, head + size)
        head++
        taken.store(head)
        return fact
    }
}

/** What a free slot holds. Its ticket is below every real one, so a store never mistakes it for a newer fact. */
private val NothingRecorded: Recorded<Observed> = Recorded(-1L, Nanos(0L), NothingFact)

private object NothingFact : Fact() {
    override val at: Where get() = Where.Delivery
    override val level: Level get() = Level.Debug

    override fun write(out: FactWriter) = Unit
}

/** A fact that is not kept gives its bytes back. */
private fun giveBack(fact: Observed) {
    if (fact is HoldsBytes) fact.release()
}
