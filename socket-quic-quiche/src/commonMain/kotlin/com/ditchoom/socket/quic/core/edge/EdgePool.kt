@file:OptIn(ExperimentalAtomicApi::class, RawPoolApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.socket.quic.QuicCloseCircumstance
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
     * Gives [buffer] back once. Its first [used] bytes are the only ones its holder wrote, and are wiped before it can
     * go to another connection: memory crosses between connections here, and only here.
     */
    fun giveBack(
        buffer: PlatformBuffer,
        used: Int,
    )

    /** The loop: [holder] holds memory; it is visited every [IDLE_PERIOD_NANOS] until it holds none. See [IdleSweep]. */
    fun watch(holder: MemoryHolder)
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
    private val sweep: IdleSweep = IdleSweep.Off,
) : StreamMemory {
    private val source: PoolSource = if (factory is BufferPool) PoolSource.Raw(factory) else PoolSource.Made(factory)

    override fun take(size: Int): PlatformBuffer {
        val taken =
            when (val from = source) {
                is PoolSource.Raw -> from.pool.acquireRaw(size)
                is PoolSource.Made -> idle.take(size, from.factory)
            }
        NativeBytes.addressing(taken, at = {}, notAddressable = {
            giveBack(taken, 0)
            raise(Raised.FactoryNotNative(taken), QuicCloseCircumstance.Ended)
        })
        return taken
    }

    override fun giveBack(
        buffer: PlatformBuffer,
        used: Int,
    ) {
        when (val to = source) {
            is PoolSource.Raw -> {
                // The shared pool lends it to any connection next.
                if (used > 0) {
                    buffer.position(0)
                    buffer.setLimit(minOf(used, buffer.capacity))
                    buffer.fill(0.toByte())
                }
                to.pool.releaseRaw(buffer)
            }
            // The connection's own: only it takes it next.
            is PoolSource.Made -> idle.keep(buffer)
        }
    }

    override fun watch(holder: MemoryHolder) = sweep.watch(holder)
}

private sealed interface PoolSource {
    class Raw(
        val pool: BufferPool,
    ) : PoolSource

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
