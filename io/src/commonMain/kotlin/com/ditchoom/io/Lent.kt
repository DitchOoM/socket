package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readText
import com.ditchoom.io.chunk.Leases
import com.ditchoom.sansio.EngineApi
import kotlin.jvm.JvmInline

/**
 * Bytes a link lends to a block ([read], [readEach]): the link's own buffer, valid only while the block
 * runs. Reading moves forward, and what is not read is the next read's; [copy] what must outlive the block. A use after the block, during a later read included,
 * throws [LentAfterScope]. One number, so a read allocates nothing to lend it.
 */
@LentDsl
@JvmInline
value class Lent
    @EngineApi
    constructor(
        @InternalIoApi val lease: Long,
    ) {
        /** Bytes not read yet. */
        val remaining: Int get() = use { it.remaining() }

        /** The byte [offset] past the next one to read (`0 until `[remaining]); moves nothing. */
        operator fun get(offset: Int): Byte =
            use { bytes ->
                if (offset !in 0 until bytes.remaining()) throw IndexOutOfBoundsException()
                bytes[bytes.position() + offset]
            }

        fun readByte(): Byte = use { it.readByte() }

        /** The next two bytes, in network order, as every multi-byte read here. */
        fun readShort(): Short = use { it.readShort() }

        fun readInt(): Int = use { it.readInt() }

        fun readLong(): Long = use { it.readLong() }

        /** The next [length] bytes as UTF-8 text. */
        fun readString(length: Int = remaining): String = use { it.readText(length) }

        /** Copies as many bytes as [into] has room for, moving both; answers how many. */
        fun readInto(into: WriteBuffer): Int =
            use { bytes ->
                val count = minOf(bytes.remaining(), into.remaining())
                val limit = bytes.limit()
                bytes.setLimit(bytes.position() + count)
                into.write(bytes)
                bytes.setLimit(limit)
                count
            }

        /** Drops the next [count] bytes: all of them unless told otherwise. */
        fun skip(count: Int = remaining) =
            use { bytes ->
                if (count !in 0..bytes.remaining()) throw IndexOutOfBoundsException()
                bytes.position(bytes.position() + count)
            }

        /** Reads all the bytes into a buffer of the caller's own, ready to read, which the caller frees. */
        fun copy(factory: BufferFactory = BufferFactory.Default): PlatformBuffer =
            use { bytes ->
                val own = factory.allocate(bytes.remaining().bytes)
                own.write(bytes)
                own.resetForRead()
                own
            }

        /**
         * Keeps every unread byte past the block, as [ByteSegments] the caller owns and must close (or write, which takes
         * them over). The link's own memory is handed over when it can let it go, so nothing is copied; otherwise the bytes
         * are copied once. What is kept is the caller's to bound, never the link's: it reads on however much that is. So a link that holds
         * its unread bytes in a bounded number of read buffers (HTTP/1.1, HTTP/2, a tunnel) hands over as many as half of those, and copies
         * from then on until some are closed. Lends nothing more after.
         *
         * ```kotlin given="socket: ByteIn, other: ByteOut"
         * val kept = socket.read { retain() }.orReturn { return Outcome.failed(it) }
         * other.write(kept) // takes them over; a caller that does not write them closes them
         * ```
         */
        fun retain(): ByteSegments = Leases.retain(lease)

        /** As [retain], added to [kept], when that copies nothing; false, and the bytes stay lent, when it would. */
        internal fun handOverTo(kept: MutableList<ByteSegments>): Boolean = Leases.handOver(lease, kept)

        override fun toString(): String = if (Leases.isOpen(lease)) "Lent($remaining bytes)" else "Lent(over)"

        /** The bytes themselves, for a protocol's own parser; nothing guards a use of them after the block. */
        @EngineApi
        fun unguarded(): ReadBuffer = bytes()

        private fun bytes(): ReadBuffer = Leases.bytes(lease)

        // Each read is one use of the lease: pinned in strict mode, so an end racing it on another thread is refused.
        private inline fun <R> use(op: (ReadBuffer) -> R): R = Leases.use(lease, op)
    }

/** [Lent] bytes were used after the block they were lent to ended: copy them inside it (`copy()`, `readInto()`). */
class LentAfterScope internal constructor() : IllegalStateException() {
    override val message: String get() = "lent bytes were used after the block they were lent to: copy them inside it"
}

/** A read of a link was started while another read of it, its block included, was running: a link has one reader. */
class ReadInProgress
    @InternalIoApi
    constructor() : IllegalStateException()
