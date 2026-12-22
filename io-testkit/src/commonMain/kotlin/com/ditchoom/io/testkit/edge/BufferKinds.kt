package com.ditchoom.io.testkit.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ThreadingMode
import kotlinx.coroutines.yield
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** The memory a transport can be given for its own buffers: each is another way through its reads and its staging. */
enum class MemoryKind {
    /** Memory with an address, freed by who took it. */
    Native,

    /** The runtime's own memory, which some platforms cannot hand to a system call. */
    Heap,
    PooledNative,
    PooledHeap,
    ;

    /** Fresh memory of this kind. */
    fun memory(): KindOfMemory =
        when (this) {
            Native -> KindOfMemory.Plain(BufferFactory.deterministic())
            Heap -> KindOfMemory.Plain(BufferFactory.managed())
            PooledNative -> KindOfMemory.Pooled(BufferFactory.deterministic())
            PooledHeap -> KindOfMemory.Pooled(BufferFactory.managed())
        }
}

/** What a transport under test takes its buffers from: [factory] goes into its config. */
sealed interface KindOfMemory {
    val factory: BufferFactory

    /** The transport is closed: a pool has every buffer back that it ever lent. */
    suspend fun assertHome()

    /** [factory] keeps no account of what it gave. */
    class Plain internal constructor(
        override val factory: BufferFactory,
    ) : KindOfMemory {
        override suspend fun assertHome() = Unit
    }

    class Pooled internal constructor(
        under: BufferFactory,
    ) : KindOfMemory {
        private val pool = BufferPool(ThreadingMode.MultiThreaded, maxPoolSize = 1_024, defaultBufferSize = 8.KiB, factory = under)

        override val factory: BufferFactory get() = pool

        override suspend fun assertHome() {
            // A close may give the last ones back from the transport's own thread: they come, or the test says how many did not.
            val began = TimeSource.Monotonic.markNow()
            while (out() != 0L && began.elapsedNow() < BOUND) yield()
            val left = out()
            pool.trim(ByteCount.ZERO)
            if (left != 0L) throw AssertionError("$left buffers of the pool never came back")
        }

        private fun out(): Long = pool.stats().let { it.poolMisses - it.currentPoolSize }
    }

    private companion object {
        val BOUND = 5.seconds
    }
}

/** What a caller can hand a transport to send. */
enum class PayloadKind {
    Native,
    Heap,
    Pooled,

    /** A window in the middle of a larger buffer. */
    Slice,

    /** A buffer that shows neither an address nor an array, as an application's own wrapper: its bytes can only be read. */
    Opaque,
    ;

    /** [bytes] in a buffer of this kind, ready to be read, for [use], which borrows it. */
    suspend fun lend(
        bytes: ByteArray,
        use: suspend (ReadBuffer) -> Unit,
    ) {
        when (this) {
            Native -> filled(BufferFactory.deterministic(), bytes, use)
            Heap -> filled(BufferFactory.managed(), bytes, use)
            Pooled -> {
                val pool =
                    BufferPool(
                        ThreadingMode.MultiThreaded,
                        maxPoolSize = 1,
                        defaultBufferSize = 8.KiB,
                        factory = BufferFactory.deterministic(),
                    )
                filled(pool, bytes, use)
                pool.trim(ByteCount.ZERO)
            }
            Slice ->
                filled(BufferFactory.managed(), byteArrayOf(OUTSIDE) + bytes + OUTSIDE) { whole ->
                    whole.position(1)
                    whole.setLimit(1 + bytes.size)
                    use(whole.slice())
                }
            Opaque -> filled(BufferFactory.managed(), bytes) { use(OpaqueBuffer(it)) }
        }
    }

    private suspend fun filled(
        from: BufferFactory,
        bytes: ByteArray,
        use: suspend (ReadBuffer) -> Unit,
    ) {
        val buffer: PlatformBuffer = from.allocate(bytes.size.bytes)
        try {
            for (byte in bytes) buffer.writeByte(byte)
            buffer.resetForRead()
            use(buffer)
        } finally {
            buffer.freeIfNeeded()
        }
    }

    /** It hides its memory on purpose. */
    private class OpaqueBuffer(
        inner: ReadBuffer,
    ) : ReadBuffer by inner

    private companion object {
        /** A byte beside the window, which nobody may send. */
        const val OUTSIDE: Byte = 0x7F
    }
}
