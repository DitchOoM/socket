@file:OptIn(ExperimentalAtomicApi::class, RawPoolApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.socket.quic.QuicCloseCircumstance
import com.ditchoom.socket.quic.core.conn.ConnWork
import com.ditchoom.socket.quic.core.observe.Pool
import com.ditchoom.socket.quic.core.observe.Published
import com.ditchoom.socket.quic.core.udp.NativeBytes
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where a connection's streams take the memory they hold bytes in, and give it back: a stream holds none while it has
 * nothing to read or send. Any thread; each taken buffer is given back once, by the side that has it, and not touched after.
 */
internal interface StreamMemory {
    /** At least [size] bytes with a native address, ready to be written from zero; memory without one goes back and raises. */
    fun take(size: Int): PlatformBuffer

    /**
     * As [take], for memory a stream's reader may see all of: nothing in it is another connection's. A caller that
     * writes every byte it lends, as a send queue does, takes with [take].
     */
    fun takeReadable(size: Int): PlatformBuffer = take(size)

    fun giveBack(buffer: PlatformBuffer)
}

/**
 * The [StreamMemory] of a connection whose caller gave it a factory. A caller's [BufferPool] (`BufferFactory.network()`, the default) lends its buffers with no handle, so a take and a
 * give-back allocate nothing and every connection shares them. Any other factory makes and frees real memory, so the
 * connection keeps one of its read buffers and one of its small chunks in [idle] for the next take.
 */
@Published
internal class EdgePool(
    factory: BufferFactory,
    private val idle: IdleBuffers,
    private val stash: StreamStash = StreamStash.Off,
    handToLoop: (ConnWork) -> Unit = {},
) : StreamMemory {
    private val source: PoolSource =
        if (factory is BufferPool) PoolSource.Raw(factory, StashSweep(handToLoop, stash, factory)) else PoolSource.Made(factory)

    init {
        when (val from = source) {
            is PoolSource.Raw -> stash.returnsTo { from.pool.releaseRaw(it) }
            is PoolSource.Made -> Unit
        }
    }

    override fun take(size: Int): PlatformBuffer = taken(size, Readable.No)

    override fun takeReadable(size: Int): PlatformBuffer = taken(size, Readable.Yes)

    private fun taken(
        size: Int,
        readable: Readable,
    ): PlatformBuffer {
        val taken =
            when (val from = source) {
                is PoolSource.Raw ->
                    stash.slots.take(size, { it.also { kept -> kept.resetForWrite() }.also { stash.touched() } }, {
                        from.pool.acquireRaw(size).also { if (readable == Readable.Yes) wiped(it) }
                    })
                is PoolSource.Made -> idle.take(size, from.factory)
            }
        StreamWatching.taken(taken)
        NativeBytes.addressing(taken, at = {}, notAddressable = {
            giveBack(taken)
            raise(Raised.FactoryNotNative(taken), QuicCloseCircumstance.Ended)
        })
        return taken
    }

    /** Memory the shared pool lent may hold another connection's bytes: a reader is lent it zeroed. */
    private fun wiped(buffer: PlatformBuffer) {
        buffer.position(0)
        buffer.setLimit(buffer.capacity)
        buffer.fill(0.toByte())
        buffer.resetForWrite()
    }

    override fun giveBack(buffer: PlatformBuffer) {
        StreamWatching.returned(buffer)
        keepOrIdle(buffer)
    }

    private fun keepOrIdle(buffer: PlatformBuffer) =
        when (val to = source) {
            is PoolSource.Raw -> to.keepOrRelease(buffer, stash)
            is PoolSource.Made -> idle.keep(buffer)
        }
}

private enum class Readable { Yes, No }

private sealed interface PoolSource {
    class Raw(
        val pool: BufferPool,
        private val sweep: StashSweep,
    ) : PoolSource {
        /** A buffer a stream is done with waits in the connection's stash for the next take, or goes back to the pool. */
        fun keepOrRelease(
            buffer: PlatformBuffer,
            stash: StreamStash,
        ) {
            if (stash.open() && buffer.capacity <= STASH_MOST_CAPACITY && stash.slots.keep(buffer) == Stashed.Kept) {
                stash.touched()
                if (stash.open()) return sweep.stashed()
                stash.freeAll()
            } else {
                pool.releaseRaw(buffer)
            }
        }
    }

    class Made(
        val factory: BufferFactory,
    ) : PoolSource
}

/** The buffers a connection on a factory that does not pool keeps between takes: one of read size, one smaller. */
@Pool
internal class IdleBuffers {
    private val small = AtomicReference<IdleSlot>(IdleSlot.Empty)
    private val large = AtomicReference<IdleSlot>(IdleSlot.Empty)

    private fun slotFor(size: Int) = if (size < LentBytes.ROOM) small else large

    fun take(
        size: Int,
        factory: BufferFactory,
    ): PlatformBuffer {
        val slot = slotFor(size)
        val now = slot.load()
        if (now is IdleSlot.Kept && now.buffer.capacity >= size && slot.compareAndSet(now, IdleSlot.Empty)) {
            return now.buffer.also { it.resetForWrite() }
        }
        return factory.allocate(size).also { it.resetForWrite() }
    }

    fun keep(buffer: PlatformBuffer) {
        if (!slotFor(buffer.capacity).compareAndSet(IdleSlot.Empty, IdleSlot.Kept(buffer))) buffer.freeIfNeeded()
    }

    /** Once the connection ended: frees what is kept, and every later [keep] frees its buffer. */
    fun close() {
        close(small)
        close(large)
    }

    private fun close(slot: AtomicReference<IdleSlot>) {
        val was = slot.exchange(IdleSlot.Closed)
        if (was is IdleSlot.Kept) was.buffer.freeIfNeeded()
    }
}

private sealed interface IdleSlot {
    data object Empty : IdleSlot

    /** The connection ended: a buffer kept now is freed instead. */
    data object Closed : IdleSlot

    class Kept(
        val buffer: PlatformBuffer,
    ) : IdleSlot
}

/** The largest buffer a connection keeps between takes: a read buffer, not one grown for a frame. */
private const val STASH_MOST_CAPACITY = 128 * 1024
