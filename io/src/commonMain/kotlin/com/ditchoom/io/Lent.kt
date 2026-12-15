package com.ditchoom.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.ByteSegments
import com.ditchoom.buffer.readString
import com.ditchoom.io.chunk.Leases
import kotlin.jvm.JvmInline

/**
 * Bytes a link lends to a block ([read], [readEach]): the link's own buffer, valid only while the block
 * runs. Reading moves forward, and what is not read is the next read's; [copy] what must outlive the block. A use after the block, during a later read included,
 * throws [LentAfterScope]. One number, so a read allocates nothing to lend it.
 */
@LentDsl
@JvmInline
value class Lent
    @InternalIoApi
    constructor(
        @InternalIoApi val lease: Long,
    ) {
        /** Bytes not read yet. */
        val remaining: Int get() = bytes().remaining()

        /** The byte [offset] past the next one to read (`0 until `[remaining]); moves nothing. */
        operator fun get(offset: Int): Byte {
            val bytes = bytes()
            if (offset !in 0 until bytes.remaining()) throw IndexOutOfBoundsException()
            return bytes[bytes.position() + offset]
        }

        fun readByte(): Byte = bytes().readByte()

        /** The next two bytes, in network order, as every multi-byte read here. */
        fun readShort(): Short = bytes().readShort()

        fun readInt(): Int = bytes().readInt()

        fun readLong(): Long = bytes().readLong()

        /** The next [length] bytes as UTF-8 text. */
        fun readString(length: Int = remaining): String = bytes().readString(length)

        /** Copies as many bytes as [into] has room for, moving both; answers how many. */
        fun readInto(into: WriteBuffer): Int {
            val bytes = bytes()
            val count = minOf(bytes.remaining(), into.remaining())
            val limit = bytes.limit()
            bytes.setLimit(bytes.position() + count)
            into.write(bytes)
            bytes.setLimit(limit)
            return count
        }

        /** Drops the next [count] bytes: all of them unless told otherwise. */
        fun skip(count: Int = remaining) {
            val bytes = bytes()
            if (count !in 0..bytes.remaining()) throw IndexOutOfBoundsException()
            bytes.position(bytes.position() + count)
        }

        /** Reads all the bytes into a buffer of the caller's own, ready to read, which the caller frees. */
        fun copy(factory: BufferFactory = BufferFactory.Default): PlatformBuffer {
            val bytes = bytes()
            val own = factory.allocate(bytes.remaining().bytes)
            own.write(bytes)
            own.resetForRead()
            return own
        }

        /**
         * Keeps every unread byte past the block, as [ByteSegments] the caller owns and must close (or write, which takes
         * them over). The link's own memory is handed over when it can let it go, so nothing is copied; otherwise the bytes
         * are copied once. Lends nothing more after.
         *
         * ```
         * val kept = socket.read { retain() }.orReturn { why -> return why }
         * other.write(kept) // takes them over; a caller that does not write them closes them
         * ```
         */
        fun retain(): ByteSegments = Leases.retain(lease)

        override fun toString(): String = if (Leases.isOpen(lease)) "Lent($remaining bytes)" else "Lent(over)"

        /** The bytes themselves, for the library's own parsers; nothing guards a use of them after the block. */
        @InternalIoApi
        fun unguarded(): ReadBuffer = bytes()

        private fun bytes(): ReadBuffer = Leases.bytes(lease)
    }

/** [Lent] bytes were used after the block they were lent to ended: copy them inside it (`copy()`, `readInto()`). */
class LentAfterScope internal constructor() : IllegalStateException() {
    override val message: String get() = "lent bytes were used after the block they were lent to: copy them inside it"
}

/** A read of a link was started while another read of it, its block included, was running: a link has one reader. */
class ReadInProgress
    @InternalIoApi
    constructor() : IllegalStateException()
