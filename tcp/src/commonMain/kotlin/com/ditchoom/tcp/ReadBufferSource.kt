package com.ditchoom.tcp

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.chunk.keepNothing
import com.ditchoom.transport.InternalSocketApi
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * The single, per-connection source of socket **read** buffers.
 *
 * Every platform `readRaw` that allocates its receive buffer from [TcpConfig.bufferFactory] (JVM
 * NIO and Linux io_uring; Apple wraps `NSData` zero-copy and Node returns V8-managed buffers, so
 * neither uses this) draws from here instead of calling `config.bufferFactory.allocate(...)` directly.
 * This removes the duplicated `BufferPool(factory = config.bufferFactory)` wiring and, more importantly,
 * makes receive-buffer reclamation **deterministic**:
 *
 * A fresh `Arena.ofAuto()` buffer allocated per read is reclaimed only by the GC Cleaner. Under high
 * read throughput (e.g. large permessage-deflate messages) those buffers accumulate to the JVM's direct
 * memory cap (`-XX:MaxDirectMemorySize`, which defaults to `-Xmx`) faster than the Cleaner frees them,
 * producing an intermittent `OutOfMemoryError: Cannot reserve … direct buffer memory`. Pooling instead
 * reuses one buffer: the consumer returns it by calling [PlatformBuffer.freeNativeMemory] once it has
 * consumed the bytes — which the codec `StreamProcessor` already does automatically ("takes ownership
 * and frees PlatformBuffers when consumed") — and that returns the buffer to this pool rather than
 * leaving it for the GC. Zero-copy is preserved: the buffer is still handed straight to the consumer.
 *
 * [ThreadingMode.MultiThreaded]: a buffer is acquired on the read coroutine but freed on the consumer
 * coroutine, which may run on a different thread.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class ReadBufferSource internal constructor(
    config: TcpConfig,
    /** For a source of one connection: whether that keeps buffers while its peer says nothing. */
    whenQuiet: WhenQuiet,
) {
    constructor(config: TcpConfig) : this(config, WhenQuiet.Keeps)

    /** Whether the source still keeps buffers for reuse: after [close] it keeps none, so each one given back is freed. */
    private enum class Life { Open, Closed }

    private val life = AtomicReference(Life.Open)

    private val memory: Memory =
        when (val factory = config.bufferFactory) {
            // A pool over a pool frees the inner one's buffers instead of giving them back, so an application's own pool is read from directly.
            is BufferPool if factory !== BufferPool.io -> Memory.Applications(factory)
            else -> {
                val pool =
                    BufferPool(
                        threadingMode = ThreadingMode.MultiThreaded,
                        // The pool's own floor (64 KiB) would round every smaller read chunk up to it.
                        defaultBufferSize = config.io.readBufferSize,
                        factory = factory,
                    )
                when (whenQuiet) {
                    WhenQuiet.Keeps -> Memory.Own(pool)
                    is WhenQuiet.GivesBack -> Memory.OwnWhileBusy(pool, whenQuiet)
                }
            }
        }

    private val pool: BufferPool get() = memory.pool

    private sealed interface Memory {
        val pool: BufferPool

        /** A buffer came back to [pool]. */
        fun cameBack() = Unit

        fun trim()

        /** Nothing is kept from now on. */
        fun end() = trim()

        /** Kept for this source, and trimmed as it ends. */
        class Own(
            override val pool: BufferPool,
        ) : Memory {
            override fun trim() = pool.keepNothing()
        }

        /** Kept for this source while it is used, and trimmed when it is quiet too. */
        class OwnWhileBusy(
            override val pool: BufferPool,
            whenQuiet: WhenQuiet.GivesBack,
        ) : Memory {
            private val quiet = QuietTrim(whenQuiet, ::trim)

            override fun cameBack() = quiet.cameBack()

            override fun trim() = pool.keepNothing()

            override fun end() {
                quiet.close()
                trim()
            }
        }

        /** Never trimmed here: what it keeps is the application's to say. */
        class Applications(
            override val pool: BufferPool,
        ) : Memory {
            override fun trim() = Unit
        }
    }

    private fun cameBack() = if (life.load() === Life.Closed) memory.trim() else memory.cameBack()

    /**
     * Acquire a read buffer of at least [minSize] bytes, reused from the pool when one is available.
     * The buffer is write-ready. Whoever takes ownership of it must return it to the pool via
     * [PlatformBuffer.freeNativeMemory] when finished (the codec stream does this on consume).
     */
    fun acquire(minSize: ByteCount): PlatformBuffer = pool.acquire(minSize) as PlatformBuffer

    /**
     * A read buffer of at least [minSize] bytes with no pool handle, so a take and its [giveBackRaw] allocate nothing.
     * Only for a buffer that never leaves the library (TLS's ciphertext): it goes back with [giveBackRaw] exactly once,
     * never with `freeNativeMemory()`, which would free its storage instead.
     */
    @OptIn(RawPoolApi::class)
    @InternalSocketApi
    fun takeRaw(minSize: ByteCount): PlatformBuffer = pool.acquireRaw(minSize)

    /** Returns a buffer from [takeRaw], once; the caller must not touch it after. */
    @OptIn(RawPoolApi::class)
    @InternalSocketApi
    fun giveBackRaw(buffer: PlatformBuffer) {
        pool.releaseRaw(buffer)
        cameBack()
    }

    /**
     * Returns a buffer from [acquire], once: to the pool while the source is open, to the factory it came from after [close].
     * What the library frees for a reader (a read's block done, bytes kept past it) goes through here; a holder that frees
     * the buffer itself with `freeNativeMemory()` after [close] returns it to the closed pool, which keeps it.
     */
    @InternalSocketApi
    fun giveBack(buffer: ReadBuffer) {
        buffer.freeIfNeeded()
        cameBack()
    }

    /**
     * Gives every idle buffer back to the factory it came from, and keeps none from now on: a buffer that is out now is freed
     * when it is given back with [giveBackRaw] or [giveBack]. For the end of the connection this source belongs to, with a
     * factory that frees by hand. Safe to call again, and from any thread.
     */
    @InternalSocketApi
    fun close() {
        life.store(Life.Closed)
        memory.end()
    }

    /** Buffers this source has had to allocate: what reusing them saved shows as a count that stops growing. */
    @InternalSocketApi
    val allocated: Long get() = pool.stats().poolMisses
}
