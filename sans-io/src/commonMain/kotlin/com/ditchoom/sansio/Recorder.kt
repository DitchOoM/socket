package com.ditchoom.sansio

import com.ditchoom.buffer.ByteCount
import kotlin.concurrent.atomics.AtomicReference

/** A fact a [Recorder] kept, with [at], the config clock's reading when it was recorded, and its order [seq]. */
@ExperimentalSansIoApi
public class Recorded internal constructor(
    public val seq: Long,
    public val at: Nanos,
    public val fact: Traced,
) {
    override fun toString(): String = "+${at.raw} ns $fact"
}

/**
 * Our memory of facts: it keeps every fact of the layers a config names ([TransportConfig.withTrace]), in a budget of
 * bytes, and does what [whenFull] says when the budget is spent. Any thread records into it, without a lock and without
 * waiting; recording never throws into the connection that records. It runs no app code except a [WhenFull.HandOver]
 * sink, on a worker.
 *
 * The budget counts [ENTRY_BYTES] for each fact: facts differ too much in size to count them exactly, and the cost
 * table (docs/perf-log.md) reports what a fact really takes.
 *
 * ```
 * val recorder = Recorder(8.MiB, WhenFull.DropOldest)                // the last 8 MiB of facts
 * val config = TransportConfig.Default.withTrace(Tcp.Everything, recorder)
 * recorder.recording().of(Tcp.Everything).forEach(::println)
 * ```
 */
@ExperimentalSansIoApi
public class Recorder<K : Kept>(
    budget: ByteCount,
    private val whenFull: WhenFull<K>,
) {
    /** How many facts the budget holds: at least 2. */
    public val capacity: Int = (budget.inWholeBytes / ENTRY_BYTES).coerceIn(2L, MAX_CAPACITY.toLong()).toInt()

    private val worker = AtomicReference(RecorderWorker.None)

    private val slots: Slots =
        when (whenFull) {
            is WhenFull.Stop -> Ordered(capacity, capacity, RecordingSink.None, CutWhy.BudgetSpent)
            is WhenFull.DropOldest -> LatestSlots(capacity)
            is WhenFull.HandOver -> Ordered(capacity, maxOf(1, capacity / PARTS), whenFull.to, CutWhy.SinkTooSlow) { worker.load() }
        }

    /** Keeps [fact] as told at [at]. Any thread; a full recorder does what [whenFull] says. */
    @PublishedApi
    internal fun add(
        at: Nanos,
        fact: Traced,
    ): Unit = slots.add(at, fact)

    /**
     * What is kept now, in the order it was recorded: of a [WhenFull.HandOver] recorder, what its sink has not taken.
     * A fact being recorded at this moment may be missing; one that is there is whole.
     */
    public fun recording(): Recording<K> = slots.recording()

    /**
     * The worker that hands a [WhenFull.HandOver] recorder's parts to its sink, set once: a config's `withTrace` sets the
     * library's. A recorder with none keeps parts until its budget is spent.
     */
    public fun runsOn(worker: RecorderWorker) {
        this.worker.compareAndSet(RecorderWorker.None, worker)
    }

    /** Nothing more is kept; what a sink has not taken is handed (here, or by the worker already handing). */
    internal fun end(): Handed = slots.end()

    override fun toString(): String = "Recorder($capacity facts, $whenFull)"

    public companion object {
        /** What the budget counts for each fact: its record, its slot, its stamp and a small fact. */
        public const val ENTRY_BYTES: Int = 64

        private const val MAX_CAPACITY = 1 shl 26
        private const val PARTS = 4
    }
}

/** Nothing more is kept; what a sink has not taken is handed. Answers whether every fact told is in the recording. */
@ExperimentalSansIoApi
public fun Recorder<out Replayable>.finish(): Handed = end()

/** What a [Recorder] kept at one moment. */
@ExperimentalSansIoApi
public class Recording<K : Kept> internal constructor(
    /** Everything kept, in the order recorded. */
    public val all: List<Recorded>,
    /** How many facts the budget pushed out, oldest first ([WhenFull.DropOldest]); zero for the others. */
    public val droppedOldest: Long,
    /** Where a [Replayable] recording stopped, or [Handed.Whole] while nothing was cut. */
    public val handed: Handed,
) {
    /** The kept facts [layers] cover, in the order recorded. */
    public fun of(layers: TraceLayers): List<Recorded> = all.filter { layers.covers(it.fact) }

    override fun toString(): String = "Recording(${all.size} facts, dropped=$droppedOldest, handed=$handed)"
}

/** The ring a [Recorder] writes into. */
internal sealed interface Slots {
    fun add(
        at: Nanos,
        fact: Traced,
    )

    fun <K : Kept> recording(): Recording<K>

    fun end(): Handed
}
