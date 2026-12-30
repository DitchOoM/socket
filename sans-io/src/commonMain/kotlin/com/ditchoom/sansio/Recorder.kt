package com.ditchoom.sansio

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.fetchAndIncrement

/** A fact a [Recorder] kept, with [at], the config clock's reading when it was recorded, and its order [seq]. */
@ExperimentalSansIoApi
public class Recorded<out F : Observed> internal constructor(
    public val seq: Long,
    public val at: Nanos,
    public val fact: F,
) {
    override fun toString(): String = "+${at.raw} ns $fact"
}

/**
 * Our memory of facts: it keeps every fact of the layers a config sends it (`TransportConfig.observe`), in a budget of
 * bytes, and does what [whenFull] says when the budget is spent. Any thread records into it, without a lock and without
 * waiting; recording never throws into the connection that records. It runs no app code except a [WhenFull.HandOver]
 * sink, on a worker.
 *
 * The budget counts [ENTRY_BYTES] for each fact: facts differ too much in size to count them exactly, and the cost
 * table (docs/perf-log.md) reports what a fact really takes. For a fact that holds bytes it counts the memory they keep from their
 * factory as well: a pool lends whole cells.
 *
 * ```
 * val recorder = Recorder(8.MiB, WhenFull.DropOldest)                // the last 8 MiB of facts
 * val config = TransportConfig.Default.observe(Tcp.Debug, recorder)
 * recorder.recording().of(Tcp).forEach(::println)
 * ```
 */
@ExperimentalSansIoApi
public class Recorder<K : Kept> private constructor(
    budget: ByteCount,
    private val whenFull: WhenFull<K>,
    stopWhy: CutWhy,
    counts: Counts,
    private val lacks: Lacks,
    /** What the recording this one is read from had lost by then. */
    lostBefore: Lost,
) {
    /** A recorder of [budget] bytes that does what [whenFull] says when it is spent. */
    public constructor(budget: ByteCount, whenFull: WhenFull<K>) :
        this(budget, whenFull, CutWhy.BudgetSpent, Counts.Memory, Lacks.None, Lost.Nothing)

    /** How many facts the budget holds: at least 2. */
    public val capacity: Int = (budget.inWholeBytes / ENTRY_BYTES).coerceIn(2L, MAX_CAPACITY.toLong()).toInt()

    /** What the budget counts: [capacity] facts of [ENTRY_BYTES]. A fact that holds bytes ([HoldsBytes]) costs those too. */
    private val budgetBytes: Long = capacity.toLong() * ENTRY_BYTES

    private val worker = AtomicReference(RecorderWorker.None)

    /** The sessions named in this recording so far: the next is `session#1`, then 2, so the same run writes the same names whatever ran before it. */
    private val sessions = AtomicInt(0)

    /** The number of a session that keeps its inputs here: 1 for the first in this recorder, and so on. */
    internal fun nextSession(): Int = sessions.fetchAndIncrement() + 1

    private val slots: Slots =
        when (whenFull) {
            is WhenFull.Stop -> Ordered(capacity, budgetBytes, capacity, RecordingSink.None, stopWhy, counts, lostBefore)
            is WhenFull.DropOldest -> LatestSlots(capacity)
            is WhenFull.HandOver ->
                Ordered(
                    capacity,
                    budgetBytes,
                    maxOf(1, capacity / PARTS),
                    whenFull.to,
                    CutWhy.SinkTooSlow,
                    counts,
                    lostBefore,
                ) { worker.load() }
        }

    /** Where the pieces this keeps lie, one for each memory they are made in. */
    private val pieces = AtomicReference<List<KeptPieces>>(emptyList())

    /** Where copies made in [memory] for this recorder lie. Any thread. */
    internal fun piecesIn(memory: BufferFactory): KeptPieces {
        while (true) {
            val now = pieces.load()
            for (known in now) if (known.memory === memory) return known
            val next = KeptPieces(memory, slots)
            if (pieces.compareAndSet(now, now + next)) return next
        }
    }

    /** Keeps [fact] as told at [at]. Any thread; a full recorder does what [whenFull] says. */
    @PublishedApi
    internal fun add(
        at: Nanos,
        fact: Observed,
    ): Unit = slots.add(at, fact)

    /**
     * What is kept now, in the order it was recorded: of a [WhenFull.HandOver] recorder, what its sink has not taken.
     * A fact being recorded at this moment may be missing; one that is there is whole.
     */
    public fun recording(): Recording<K> = slots.recording(lacks)

    /**
     * The worker that hands a [WhenFull.HandOver] recorder's parts to its sink, set once: a config's `observe` sets the
     * library's. A recorder with none keeps parts until its budget is spent.
     */
    public fun runsOn(worker: RecorderWorker) {
        this.worker.compareAndSet(RecorderWorker.None, worker).let { }
    }

    /**
     * Whether a fact that holds [bytes] more would be kept now: false once the recording is cut, finished or released, or when
     * the budget could not take them. A cheap look, so a copy of real bytes is not made for a recording that will not keep it;
     * the answer is not a promise, [add] decides.
     */
    @PublishedApi
    internal fun admits(bytes: Int): Boolean = slots.admits(bytes)

    /** A fact told at [at] that holds [bytes] was not kept, for the budget has no room for it: the recording stops here, for its cut. */
    @PublishedApi
    internal fun refuse(
        at: Nanos,
        bytes: Int,
    ): Unit = slots.refuse(at, bytes)

    /** This holds a recording that was cut at [at] when it was read: nothing more is kept, and nothing is lost by that. */
    internal fun cut(at: Nanos): Unit = slots.cut(at)

    /** Nothing more is kept; what a sink has not taken is handed (here, or by the worker already handing). */
    internal fun end(): Handed = slots.end()

    /**
     * What the budget counts now: [ENTRY_BYTES] for each fact kept, and the memory the facts keep from their factory ([HoldsBytes]), the cell
     * that small pieces are being put in among it. Zero once the recorder was released and everything was given back.
     */
    public val used: ByteCount get() = slots.used().bytes

    /**
     * Gives back everything kept: every fact's bytes are returned to the factory they came from, and nothing more is
     * recorded. [recording] is empty after it and says it was cut ([CutWhy.Released]), so it can never look whole. The facts of
     * a [Recording] read before are gone with it: do not read them after. A [WhenFull.HandOver] recorder gives back each part
     * once its sink has returned, so it holds only what the sink has not taken. Any thread, any number of times.
     */
    public fun release() {
        slots.drop()
        for (one in pieces.load()) one.shut()
    }

    override fun toString(): String = "Recorder($capacity facts, $whenFull)"

    public companion object {
        /**
         * A recorder that holds a recording read back from a file ([RecordingFile.read]): [budget] bytes, closed for good at once when
         * the file said it was cut ([cut]), so it never reads as whole. [lacks] is what the file does not have.
         */
        internal fun readBack(
            budget: ByteCount,
            cut: Handed,
            lacks: Lacks,
        ): Recorder<FromStart> =
            when (cut) {
                Handed.Whole -> Recorder(budget, WhenFull.Stop, CutWhy.BudgetSpent, Counts.Content, lacks, Lost.Nothing)
                is Handed.CutAt -> Recorder(budget, WhenFull.Stop, cut.why, Counts.Content, lacks, cut.lost)
            }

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
    public val all: List<Recorded<Observed>>,
    /** How many facts the budget pushed out, oldest first ([WhenFull.DropOldest]); zero for the others. */
    public val droppedOldest: Long,
    /** Where a [Replayable] recording stopped, or [Handed.Whole] while nothing was cut. */
    public val handed: Handed,
    /** What its machines were given and it does not have: a recording read from an older file. */
    public val lacks: Lacks = Lacks.None,
) {
    /** The kept facts of [layer], in the order recorded, each as the layer's sealed type: no cast. */
    public fun <T : Observed> of(layer: Layer<T>): List<Recorded<T>> {
        val kept = ArrayList<Recorded<T>>()
        for (r in all) {
            if (layer.covers(r.fact)) {
                @Suppress("UNCHECKED_CAST") // covers() is the layer's own check that the fact is a T
                kept.add(r as Recorded<T>)
            }
        }
        return kept
    }

    /** The kept facts [layers] admits, at the levels it names, in the order recorded. */
    public fun of(layers: Selection): List<Recorded<Observed>> = all.filter { layers.admits(it.fact) }

    override fun toString(): String = "Recording(${all.size} facts, dropped=$droppedOldest, handed=$handed)"
}

/**
 * A fact that holds bytes of the memory a factory lent (a copy of what arrived): the [Recorder] counts the memory
 * they keep in its budget, and calls [release] once the fact is no longer kept (dropped, handed to a sink that returned, or the recorder
 * released). [release] may be called more than once; only the first gives the bytes back.
 *
 * A protocol author or a test kit on top of this library implements this interface (a layer's fact that holds received bytes), so it is open to implementers with no opt-in; a member added later has a default body.
 */
@ExperimentalSansIoApi
public interface HoldsBytes {
    /** The bytes this fact holds, counted in the budget besides [Recorder.ENTRY_BYTES]. Fixed while it is kept. */
    public val held: ByteCount

    /** Gives the bytes back. */
    public fun release()
}

/** The ring a [Recorder] writes into, and the budget it writes with. */
internal sealed interface Slots : PieceBudget {
    fun add(
        at: Nanos,
        fact: Observed,
    )

    fun admits(bytes: Int): Boolean

    fun refuse(
        at: Nanos,
        bytes: Int,
    )

    /** Ends the recording at [at] as if its budget were spent. */
    fun cut(at: Nanos)

    fun used(): Long

    fun drop()

    fun <K : Kept> recording(lacks: Lacks): Recording<K>

    fun end(): Handed
}
