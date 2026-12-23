@file:OptIn(InternalBufferApi::class, InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.PoolBackedMemory
import com.ditchoom.quic.quiche.core.conn.ClientSession
import com.ditchoom.quic.quiche.core.conn.LoopMemory
import com.ditchoom.quic.quiche.core.loop.LOOP_LANES
import com.ditchoom.quic.quiche.core.testing.PoolOutEvidence
import com.ditchoom.quic.quiche.core.testing.PoolOutEvidence.OutRun
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Observer
import com.ditchoom.transport.Buffers
import com.ditchoom.transport.BuffersEnded
import com.ditchoom.transport.TransportConfig
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Who holds a run of the process's I/O pool. A run is named by what holds it: a structure of the process that keeps memory for
 * its own life ([ProcessLong], each with a documented maximum), the connection or listener whose [OwnedFactory] took it
 * ([Taker]), or nobody the test can name ([Unnamed]). The names are a closed list, so a run is always one of them.
 */
internal sealed interface PoolOwner {
    val label: String

    /** Memory kept for the life of a shared client loop or of the process, never by a connection. */
    sealed interface ProcessLong : PoolOwner

    /** What a shared client loop takes when it starts: receive slots, send batch, lanes, copy slots, drain slots, session scratch. Fixed per loop. */
    data object LoopOwn : ProcessLong {
        override val label = "shared loops' own memory"
    }

    /** The receive slab the link-lane sockets of a loop share, made by the first of them and kept until the loop stops: one slab, RECEIVE_SLOTS runs, a loop. */
    data object LoopSlab : ProcessLong {
        override val label = "shared loops' link receive slab"
    }

    /** The copy slots a loop made on use past its own: at most [LoopMemory.COPY_CAP] less [LoopMemory.COPY_SLOTS] a loop, kept until it stops. */
    data object LoopCopySlots : ProcessLong {
        override val label = "shared loops' copy slots made on use"
    }

    /** The spare send batches a loop made while sockets refused: as many as endpoints ever waited at once, plus one, kept until it stops. */
    data object LoopSpareBatches : ProcessLong {
        override val label = "shared loops' spare send batches"
    }

    /** The process's bank of idle read buffers: at most [com.ditchoom.quic.quiche.core.edge.IdleReadBank.SLOTS]. */
    data object IdleBank : ProcessLong {
        override val label = "the bank of idle reads"
    }

    /** What the factory named [name] took (a client connection, or a listener and the connections it accepted) and nobody else holds. */
    class Taker(
        val name: String,
    ) : PoolOwner {
        override val label: String get() = name
    }

    /** In the pool's count and in no tracked factory's, no loop's and not the bank's: earlier tests, or code that takes the shared pool directly. */
    data object Unnamed : PoolOwner {
        override val label = "unnamed"
    }
}

/**
 * A factory that hands a connection or listener its memory from the process's I/O pool and remembers each buffer not yet given
 * back: its address, its size, the thread and the stack that took it. The test kit's way to say whose a run is (the decision in
 * `pool-owner-tag`: wrap the injected factory, change nothing in the buffer library); only tests make one, so production code
 * has no check. It is a [PoolBackedMemory] over the process's pool, which the library treats as the process's own network
 * factory (`isProcessNetworkFactory`): idle reads pass through the bank as they do for a default connection.
 */
internal class OwnedFactory private constructor(
    val name: String,
    private val inner: BufferFactory,
) : BufferFactory,
    PoolBackedMemory {
    private val live: MutableSet<Live> = ConcurrentHashMap.newKeySet()

    /**
     * What a connection stages its writes in: the process's pool itself, taken and given back raw, as for the default factory. A
     * factory that is not a pool is put behind a private pool of its own, whose idle links nobody trims when the connection ends,
     * and each of them would be a run of the process's pool held for good: not what a default connection does.
     */
    override val pool: BufferPool get() = BufferPool.io

    override val allocatesNativeMemory: Boolean get() = inner.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        begun.incrementAndGet()
        try {
            val buffer = inner.allocate(size, byteOrder)
            val thread = Thread.currentThread().name
            threads.add(thread)
            val entry = Live(name, buffer.nativeMemoryAccess?.nativeAddress?.toLong(), buffer.capacity, thread, Throwable())
            live.add(entry)
            return OwnedBuffer(buffer, entry, live)
        } finally {
            ended.incrementAndGet()
        }
    }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = inner.wrap(array, byteOrder)

    /**
     * The buffers this factory made and nobody gave back. A snapshot taken while buffers are given back: `toList()` reads the
     * size and then the first element, so a set that empties between the two throws; the copy constructor takes the elements
     * in one pass.
     */
    fun held(): List<Live> = ArrayList(live)

    /** One buffer not given back: who took it, where, and where its memory starts. */
    class Live(
        val factory: String,
        val address: Long?,
        val capacity: Int,
        val thread: String,
        val taken: Throwable,
    ) {
        @Volatile var freed: Boolean = false
        val at: Long = System.nanoTime()

        /** The frames of the take that are ours, nearest first. */
        val frames: List<StackTraceElement> by lazy {
            taken.stackTrace.filter {
                it.className.startsWith("com.ditchoom.") &&
                    !it.className.contains("OwnedFactory") &&
                    !it.className.startsWith("com.ditchoom.buffer.")
            }
        }

        /** Which structure took it, from the stack: a loop's own memory, a copy slot made on use and a spare batch are told by where they were made. */
        val owner: PoolOwner by lazy {
            fun inMethod(
                cls: String,
                method: String,
            ) = frames.any { it.className.substringBefore('$').endsWith(cls) && it.methodName.startsWith(method) }
            when {
                inMethod("CopySlots", "take") -> PoolOwner.LoopCopySlots
                frames.any { it.methodName.startsWith("spareOf") } -> PoolOwner.LoopSpareBatches
                inMethod("LoopSet", "start") -> PoolOwner.LoopOwn
                inMethod("SlabSource", "slab") -> PoolOwner.LoopSlab
                else -> PoolOwner.Taker(factory)
            }
        }

        fun site(): String =
            frames.take(SITE_FRAMES).joinToString(" <- ") {
                "${it.className.substringAfterLast('.').substringBefore('$')}.${it.methodName}(${it.fileName}:${it.lineNumber})"
            }
    }

    /** Takes and gives begun and ended: equal at both ends of a read, with none in flight, when no tracked buffer moved. */
    data class Moves(
        val begun: Long,
        val ended: Long,
    ) {
        val inFlight: Boolean get() = begun != ended
    }

    private class OwnedBuffer(
        private val delegate: PlatformBuffer,
        private val entry: Live,
        private val live: MutableSet<Live>,
    ) : PlatformBuffer by delegate,
        CloseableBuffer,
        BufferWrapper {
        override fun wrapped(): PlatformBuffer = delegate

        override val isFreed: Boolean get() = entry.freed

        override fun freeNativeMemory() {
            if (entry.freed) return
            begun.incrementAndGet()
            try {
                entry.freed = true
                live.remove(entry)
                delegate.freeNativeMemory()
            } finally {
                ended.incrementAndGet()
            }
        }
    }

    companion object {
        private const val SITE_FRAMES = 6
        private val begun = AtomicLong(0)
        private val ended = AtomicLong(0)
        private val all = ConcurrentLinkedQueue<OwnedFactory>()
        private val numbers = ConcurrentHashMap<String, AtomicInteger>()
        private val threads: MutableSet<String> = ConcurrentHashMap.newKeySet()

        /** The threads that took memory for a connection or listener since [forget]: the ones a run taken by a library thread may be this test's. */
        fun threadsSeen(): Set<String> = threads.toSet()

        /** A new factory over the process's I/O pool, named [role] and a number (`client#17`), remembered until [forget]. */
        fun of(role: String): OwnedFactory =
            OwnedFactory(
                "$role#${numbers.computeIfAbsent(role) { AtomicInteger(0) }.incrementAndGet()}",
                BufferPool.io,
            ).also { all.add(it) }

        /**
         * A config of the process's defaults whose memory comes from a new factory named [role], and that observes [Buffers]: the
         * seat of each connection tells, when the connection ends with a buffer still out, what it took, gave back and holds ([seatsSaid]).
         */
        fun config(role: String): TransportConfig {
            val factory = of(role)
            return TransportConfig.Default.withBufferFactory(factory).observe(
                Buffers.at(Level.Warning),
                Observer { fact ->
                    if (fact is BuffersEnded) {
                        said.add(
                            Said(factory.name, "${fact.at}: took ${fact.took}, gave back ${fact.gaveBack}, still out ${fact.stillOut}"),
                        )
                    }
                },
            )
        }

        /** What a connection's seat told at its end when something was still out: the factory it took from, and what it said. */
        class Said(
            val factory: String,
            val text: String,
        )

        private val said = ConcurrentLinkedQueue<Said>()

        fun seatsSaid(): List<Said> = said.toList()

        fun moves(): List<Any> {
            val done = ended.get()
            return listOf(Moves(begun.get(), done))
        }

        /** Every buffer of every factory made since [forget] that nobody gave back. */
        fun everyHeld(): List<Live> = all.flatMap { it.held() }

        /** How many tracked buffers are out and held by a connection or listener (no structure of the process): the cheap question a wait asks. */
        fun heldByTakers(): Int = all.sumOf { f -> f.held().count { it.owner is PoolOwner.Taker } }

        /** How many factories were made: the connections and listeners the test opened, the most spare batches a loop was ever made for. */
        fun created(): Int = numbers.values.sumOf { it.get() }

        /** Forgets the factories made so far; what they still hold stays out of the pool, and is not named again. */
        fun forget() {
            all.clear()
            said.clear()
            threads.clear()
        }
    }
}

/**
 * The runs of the I/O pool that are out, each with its owner, read as one value: the pool's slabs scanned once, the factories'
 * buffers and the shared loops' changes the same before and after (see [PoolRuns.consistently]). The sum of the owners' runs is the
 * pool's own count of this scan by construction: every out run is in the list once, with the owner that holds its memory or
 * [PoolOwner.Unnamed].
 */
internal class PoolOwners private constructor(
    val held: List<Held>,
    /** Shared client loops running when this was read. */
    val loops: Int,
) {
    class Held(
        val owner: PoolOwner,
        val run: OutRun,
        val live: OwnedFactory.Live?,
    )

    /** The pool's runs out by this scan. */
    val total: Int get() = held.size

    fun runs(owner: PoolOwner): Int = held.count { it.owner == owner }

    /** The runs a connection or listener holds: after everything ended, none. */
    val takers: List<Held> get() = held.filter { it.owner is PoolOwner.Taker }

    val unnamed: Int get() = runs(PoolOwner.Unnamed)

    /** The runs out by pool class. */
    fun byClass(): Map<String, Int> = held.groupingBy { it.run.poolClass }.eachCount().toSortedMap()

    /**
     * The process-long owners that hold more than their documented maximum, one line each. [connections] is the number of
     * connections the test has opened, the most spare batches a loop can ever have been made for.
     */
    fun overTheirMaximum(connections: Int): List<String> =
        PROCESS_LONG.mapNotNull { owner ->
            val max = maximum(owner, connections)
            val now = runs(owner)
            if (now > max) "${owner.label}: $now runs, at most $max for $loops loops" else null
        }

    private fun maximum(
        owner: PoolOwner.ProcessLong,
        connections: Int,
    ): Int =
        when (owner) {
            is PoolOwner.LoopOwn -> loops * LOOP_OWN_RUNS
            is PoolOwner.LoopSlab -> loops * RECEIVE_SLOTS
            is PoolOwner.LoopCopySlots -> loops * (LoopMemory.COPY_CAP - LoopMemory.COPY_SLOTS)
            is PoolOwner.LoopSpareBatches -> connections
            is PoolOwner.IdleBank -> IdleReadBank.SLOTS
        }

    /** What holds the pool's runs, by owner, and for a connection's or listener's the place each was taken. */
    fun describe(): String =
        buildString {
            append(
                "pool runs out by owner (",
            ).append(total).append(" in all, by class ").append(byClass()).append(", ").append(loops).append(" shared loops):")
            val takers = held.filter { it.owner is PoolOwner.Taker }
            if (takers.isNotEmpty()) {
                append("\n  held by connections and listeners that ended: ").append(takers.size)
                for ((site, there) in takers.groupBy { it.live?.site() ?: "(no take site)" }.entries.sortedByDescending { it.value.size }) {
                    val names = there.map { (it.owner as PoolOwner.Taker).name }.distinct()
                    append(
                        "\n      x",
                    ).append(there.size).append(' ').append(there.map { it.run.poolClass }.distinct()).append(" taken at ").append(site)
                    append("\n        by ").append(names.take(NAMES_SHOWN)).append(
                        if (names.size >
                            NAMES_SHOWN
                        ) {
                            " and ${names.size - NAMES_SHOWN} more"
                        } else {
                            ""
                        },
                    )
                    val lives = there.mapNotNull { it.live }
                    append(", threads ").append(lives.map { it.thread.substringBefore(" @") }.distinct().take(THREADS_SHOWN))
                    lives.minOfOrNull { it.at }?.let {
                        append(
                            ", the oldest taken ",
                        ).append((System.nanoTime() - it) / NANOS_PER_MS).append(" ms ago")
                    }
                }
            }
            for ((owner, runs) in held
                .filter { it.owner !is PoolOwner.Taker }
                .groupBy { it.owner }
                .entries
                .sortedBy { rank(it.key) }) {
                append("\n  ").append(owner.label).append(": ").append(runs.size)
            }
        }

    /**
     * What the connections' seats told at their ends against the runs named here: the factories each says still hold something, and
     * whether the two lists name the same ones. A seat counts what a connection took and has not given back as of its end; the run
     * list is the pool's, read when the test settled, so a hold that outlives the seat's word is only here, and a buffer a seat
     * counts that is not a pool run (above the pool's largest class) is only there.
     */
    fun agreement(said: List<OwnedFactory.Companion.Said>): String {
        val runs = takers.map { (it.owner as PoolOwner.Taker).name }.toSortedSet()
        val seats = said.map { it.factory }.toSortedSet()
        return buildString {
            append(
                "seats that told a buffer still out at a connection's end: ",
            ).append(said.size).append(" by ").append(seats.size).append(" factories")
            said.take(SAID_SHOWN).forEach { append("\n  ").append(it.factory).append(' ').append(it.text) }
            if (said.size > SAID_SHOWN) append("\n  and ").append(said.size - SAID_SHOWN).append(" more")
            append("\n  the seats and the run list ")
            append(
                if (runs ==
                    seats
                ) {
                    "agree"
                } else {
                    "differ: only the seats name ${(seats - runs).take(
                        NAMES_SHOWN,
                    )}, only the runs name ${(runs - seats).take(NAMES_SHOWN)}"
                },
            )
        }
    }

    private fun rank(owner: PoolOwner): Int =
        when (owner) {
            is PoolOwner.Taker -> 0
            is PoolOwner.Unnamed -> 1
            is PoolOwner.ProcessLong -> 2
        }

    companion object {
        private val PROCESS_LONG: List<PoolOwner.ProcessLong> =
            listOf(PoolOwner.LoopOwn, PoolOwner.LoopSlab, PoolOwner.LoopCopySlots, PoolOwner.LoopSpareBatches, PoolOwner.IdleBank)

        /**
         * The most runs a started client loop holds for itself: its receive slots, its send batch, its lanes, the copy slots made
         * with it, its drain slots and its session scratch (the native stack's record arrays add a few more).
         */
        val LOOP_OWN_RUNS: Int =
            RECEIVE_SLOTS + 1 + LOOP_LANES + LoopMemory.COPY_SLOTS + LoopMemory.DRAIN_SLOTS + ClientSession.SCRATCH_SLOTS + 2 + LOOP_LANES

        private const val NAMES_SHOWN = 6
        private const val SAID_SHOWN = 8
        private const val THREADS_SHOWN = 4
        private const val RECEIVE_SLOTS = 64
        private const val NANOS_PER_MS = 1_000_000L

        /** The pool's runs out and who holds each, read once; read again when a tracked buffer or a loop's memory moved during it. */
        fun snapshot(): PoolOwners = PoolRuns.consistently(changes = PoolRuns::changesOfEverything) { read() }

        private fun read(): PoolOwners {
            val runs = PoolOutEvidence.outRunList()
            val tracked = HashMap<Long, OwnedFactory.Live>()
            for (live in OwnedFactory.everyHeld()) live.address?.let { tracked[it] = live }
            val bank = bankAddresses()
            return PoolOwners(
                runs.map { run ->
                    val live = tracked[run.address]
                    when {
                        // A buffer that rests in the bank is the bank's, whichever factory took it from the pool.
                        run.address in bank -> Held(PoolOwner.IdleBank, run, live)
                        live != null -> Held(live.owner, run, live)
                        else -> Held(PoolOwner.Unnamed, run, null)
                    }
                },
                PoolRuns.startedLoops(),
            )
        }

        /** Where the buffers parked in the process's idle read bank start. */
        private fun bankAddresses(): Set<Long> {
            val cells = PoolOutEvidence.field(IdleReadBank.process, "cells") ?: return emptySet()
            val slots = PoolOutEvidence.atomicValue(PoolOutEvidence.field(cells, "slots")) as? Array<*> ?: return emptySet()
            return slots
                .filterIsInstance<IdleBuffer>()
                .mapNotNull {
                    it.buffer.nativeMemoryAccess
                        ?.nativeAddress
                        ?.toLong()
                }.toSet()
        }
    }
}
