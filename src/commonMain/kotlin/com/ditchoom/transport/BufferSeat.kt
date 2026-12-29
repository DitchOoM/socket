@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class, InternalBufferApi::class, InternalIoApi::class)

package com.ditchoom.transport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferWrapper
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.CloseableBuffer
import com.ditchoom.buffer.InternalBufferApi
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.PoolBackedMemory
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Fact
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.Where
import com.ditchoom.sansio.tell
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * One connection's own place at its config's [BufferFactory]: what the connection takes through it is counted, and what it gives
 * back, by size class, so that at its end [finish] can tell what is still out ([BuffersEnded]), and while it runs a growth in
 * what it holds out, a failed allocation, and at [Level.Debug] each buffer, are told. Each fact is told at its own level, and a
 * route takes it when its level is at or above the one the route asked [Buffers] at.
 *
 * A seat exists only when somebody observes [Buffers], at any level: [of] answers the factory itself, unchanged, otherwise, so
 * with no observer of [Buffers] nothing is counted, wrapped or allocated, and the connection's hot path has no check at all
 * (the factory it was given is the one it uses). With a seat, each buffer is wrapped in one small object that notes its
 * [freeNativeMemory] and each take or give-back is two atomic adds; both are paid only by a connection that is observed.
 *
 * Only memory taken through the seat is seen. Code that recognises the shared pool and takes it directly bypasses it, and a
 * buffer wrapped around a byte array is not counted: it needs no giving back.
 */
@InternalSocketApi
open class BufferSeat private constructor(
    private val inner: BufferFactory,
    private val watch: Watch.On,
    named: Naming,
) : BufferFactory,
    BoundaryCopies {
    /** The factory this seat counts: what a check of "is this the process's factory" looks through the seat to. */
    val over: BufferFactory get() = inner

    private val naming = AtomicReference<Naming>(named)

    // A seat hides nothing of the factory it wraps: a managed copy across the native boundary is still counted by it (and a
    // test's strict factory still fails on it).
    override fun copied(bytes: Int) {
        (inner as? BoundaryCopies)?.copied(bytes)
    }

    /**
     * A seat over memory that is a pool, or is backed by one: what a connection stages its writes in is that pool, taken and given
     * back raw (not counted by the seat), as for the same connection unobserved. Over memory that is no pool a seat is the plain one.
     */
    private class PoolSeat(
        inner: BufferFactory,
        watch: Watch.On,
        named: Naming,
        override val pool: BufferPool,
    ) : BufferSeat(inner, watch, named),
        PoolBackedMemory

    /** What the seat's facts are about: a connection not named yet (an accepted one, until its accept is told) tells none. */
    internal sealed interface Naming {
        object Unnamed : Naming

        class Named(
            val at: Where.Link,
        ) : Naming
    }

    /** Tells what [make] builds about the connection, when it has a name and [level] is asked for. */
    private inline fun told(
        level: Level,
        crossinline make: (Where.Link) -> Fact,
    ) {
        val now = naming.load()
        if (now is Naming.Named) watch.tell(Buffers, level) { make(now.at) }
    }

    /** The connection is called [at] from now on: what is told from here carries it. Once; a seat named already keeps its name. */
    fun named(at: Where.Link) {
        naming.compareAndSet(Naming.Unnamed, Naming.Named(at)).let { }
    }

    private val tookPerClass = Array(SizeClass.COUNT) { AtomicLong(0L) }
    private val backPerClass = Array(SizeClass.COUNT) { AtomicLong(0L) }
    private val tookBytes = AtomicLong(0L)
    private val backBytes = AtomicLong(0L)
    private val outBytes = AtomicLong(0L)
    private val outBuffers = AtomicLong(0L)
    private val mostOut = AtomicLong(0L)
    private val growthMark = AtomicLong(GROWTH_FLOOR)
    private val finished = AtomicBoolean(false)

    override val allocatesNativeMemory: Boolean get() = inner.allocatesNativeMemory

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer {
        val bytes = size.inWholeBytes
        val buffer =
            try {
                inner.allocate(size, byteOrder)
            } catch (e: Throwable) {
                told(Level.Problem) { BufferNotAllocated(it, size, e) }
                throw e
            }
        took(bytes)
        return SeatedBuffer(buffer, this, bytes)
    }

    override fun wrap(
        array: ByteArray,
        byteOrder: ByteOrder,
    ): PlatformBuffer = inner.wrap(array, byteOrder)

    override fun decorate(buffer: PlatformBuffer): PlatformBuffer = inner.decorate(buffer)

    /** The connection replaced a buffer of [from] with one of [to]: told at [Level.Info], when somebody asks for it. */
    fun grew(
        from: ByteCount,
        to: ByteCount,
    ) = told(Level.Info) { BufferGrew(it, from, to) }

    private fun took(bytes: Long) {
        tookPerClass[SizeClass.of(bytes).index].addAndFetch(1L).let { }
        tookBytes.addAndFetch(bytes).let { }
        val out = outBytes.addAndFetch(bytes)
        val buffers = outBuffers.addAndFetch(1L)
        while (true) {
            val most = mostOut.load()
            if (out <= most || mostOut.compareAndSet(most, out)) break
        }
        while (true) {
            val mark = growthMark.load()
            if (out < mark) break
            if (growthMark.compareAndSet(mark, maxOf(mark * 2, out))) {
                told(Level.Warning) { BuffersGrowing(it, out.bytes, buffers) }
                break
            }
        }
        told(Level.Debug) { BufferTaken(it, bytes.bytes) }
    }

    internal fun gaveBack(bytes: Long) {
        backPerClass[SizeClass.of(bytes).index].addAndFetch(1L).let { }
        backBytes.addAndFetch(bytes).let { }
        outBytes.addAndFetch(-bytes).let { }
        outBuffers.addAndFetch(-1L).let { }
        told(Level.Debug) { BufferGivenBack(it, bytes.bytes) }
    }

    /** The connection ended: told once, what it took, gave back, and still holds. Any thread; later calls tell nothing. */
    fun finish() {
        if (!finished.compareAndSet(expectedValue = false, newValue = true)) return
        // A clean end is an Info, one with something still out a Warning: each is built only when a route takes its level.
        val clean = outBuffers.load() <= 0L
        told(if (clean) Level.Info else Level.Warning) {
            val stillOut =
                if (clean) {
                    BufferCounts.None
                } else {
                    BufferCounts(
                        LongArray(SizeClass.COUNT) { i -> maxOf(0L, tookPerClass[i].load() - backPerClass[i].load()) },
                        outBytes.load().coerceAtLeast(0L).bytes,
                    )
                }
            BuffersEnded(it, counts(tookPerClass, tookBytes.load()), counts(backPerClass, backBytes.load()), stillOut, mostOut.load().bytes)
        }
    }

    override fun toString(): String = "BufferSeat(${naming.load()} over $inner)"

    private fun counts(
        classes: Array<AtomicLong>,
        bytes: Long,
    ) = BufferCounts(LongArray(SizeClass.COUNT) { classes[it].load() }, bytes.bytes)

    companion object {
        /** Where the doubling of what a connection holds out is first told: 1 MiB. */
        val GROWTH_FLOOR: Long = 1L shl 20

        /**
         * The seat of the connection [at] over [factory] when [watch] has a route observing [Buffers] at any level, else [factory]
         * itself. Use what it answers in place of [factory] for the connection; keep a [BufferSeat] to [finish] at its end.
         */
        fun of(
            factory: BufferFactory,
            watch: Watch,
            at: Where.Link,
        ): BufferFactory =
            when {
                factory is BufferSeat -> factory
                watch is Watch.On && watch.observesBuffers() -> seatOver(factory, watch, Naming.Named(at))
                else -> factory
            }

        /**
         * As [of], for a connection that is called something only later (an accepted one): its facts are told from [named] on, and it
         * tells none if it is never named.
         */
        fun unnamed(
            factory: BufferFactory,
            watch: Watch,
        ): BufferFactory = if (watch is Watch.On && watch.observesBuffers()) seatOver(factory, watch, Naming.Unnamed) else factory

        /** [factory] is a seat: its connection is called [at] from now on. Nothing otherwise. */
        fun name(
            factory: BufferFactory,
            at: Where.Link,
        ) {
            if (factory is BufferSeat) factory.named(at)
        }

        /** A connection that took its memory from [factory] replaced a buffer of [from] with one of [to]: told when [factory] is a seat. */
        fun grew(
            factory: BufferFactory,
            from: ByteCount,
            to: ByteCount,
        ) {
            if (factory is BufferSeat) factory.grew(from, to)
        }

        private fun seatOver(
            factory: BufferFactory,
            watch: Watch.On,
            named: Naming,
        ): BufferSeat {
            val pool = factory as? BufferPool ?: (factory as? PoolBackedMemory)?.pool
            return if (pool != null) PoolSeat(factory, watch, named, pool) else BufferSeat(factory, watch, named)
        }

        /**
         * [buffer] leaves the connection that took it for another's (the idle read bank): when it is a seat's, the seat counts it
         * given back now, once, and the buffer answered is the memory itself, which nobody counts again, so whoever frees it later
         * neither counts it twice nor frees it twice. Any other buffer is answered as it is.
         */
        fun unseated(buffer: PlatformBuffer): PlatformBuffer = if (buffer is SeatedBuffer) buffer.unseat() else buffer

        /** The connection's end is [factory]'s to tell, when [factory] is a seat: nothing otherwise. */
        fun finish(factory: BufferFactory) {
            if (factory is BufferSeat) factory.finish()
        }
    }
}

/** Whether some route observes [Buffers] at all: the most severe of its facts is a [Level.Problem], so a route at any level takes some. */
private fun Watch.On.observesBuffers(): Boolean = wants(Buffers, Level.Problem)

/** A buffer of a [BufferSeat]: it notes, once, that it was given back. */
private class SeatedBuffer(
    private val delegate: PlatformBuffer,
    private val seat: BufferSeat,
    private val size: Long,
) : PlatformBuffer by delegate,
    CloseableBuffer,
    BufferWrapper {
    private val freed = AtomicBoolean(false)

    override fun wrapped(): PlatformBuffer = delegate

    override val isFreed: Boolean get() = freed.load()

    override fun freeNativeMemory() {
        if (!freed.compareAndSet(expectedValue = false, newValue = true)) return
        delegate.freeNativeMemory()
        seat.gaveBack(size)
    }

    /** The seat counts this buffer given back and the memory is answered unwrapped; a buffer already given back is answered as it is. */
    fun unseat(): PlatformBuffer {
        if (!freed.compareAndSet(expectedValue = false, newValue = true)) return this
        seat.gaveBack(size)
        return delegate
    }
}

/**
 * This config for one accepted connection: with [Buffers] observed at any level, a seat of its own over its factory, named when the
 * server tells the accept; otherwise this config itself. Every platform's server calls it where it makes the accepted socket.
 */
@InternalSocketApi
fun TransportConfig.forAccepted(): TransportConfig {
    val memory = BufferSeat.unnamed(bufferFactory, watch)
    return if (memory === bufferFactory) this else withBufferFactory(memory)
}
