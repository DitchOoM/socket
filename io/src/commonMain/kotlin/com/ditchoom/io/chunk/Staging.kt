@file:OptIn(RawPoolApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferOverflowException
import com.ditchoom.buffer.KiB
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.ChainedWriteBuffer
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.io.InternalIoApi

/**
 * Buffers that never leave the library, shared by every link that was given the same [memory]: a value is encoded into
 * one to be sent, and a frame that spans reads is put together in one. Taken and given back on any thread. When [memory]
 * is a [BufferPool] the buffers go through its raw take and give-back (no wrapper, no allocation once warm); any other
 * factory is put behind a pool of its own memory (as `ReadBufferSource` does for reads), so a plain factory costs no
 * allocation per send either: staging over it allocated 336 B per encoded-value send (`ScopedIoAllocationTest`).
 */
@InternalIoApi class Staging(
    private val memory: BufferFactory,
) {
    /** The pool this memory is behind: where a stream over a link's held runs takes the copy it makes for a frame in two. */
    internal val pool: BufferPool =
        memory as? BufferPool
            ?: BufferPool(threadingMode = ThreadingMode.MultiThreaded, defaultBufferSize = STAGING_BYTES, factory = memory)

    /** A write-ready buffer of at least [size] bytes; back with [giveBack], once. */
    fun take(size: Int): PlatformBuffer = pool.acquireRaw(size.bytes)

    fun giveBack(buffer: PlatformBuffer) = pool.releaseRaw(buffer)

    /** [bytes] copied into a buffer of this memory that its holder frees with `freeNativeMemory`; [bytes] is read to its limit. */
    fun owned(bytes: com.ditchoom.buffer.ReadBuffer): com.ditchoom.buffer.ReadBuffer {
        val own = pool.acquire(bytes.remaining().bytes)
        own.write(bytes)
        own.resetForRead()
        return own
    }

    /** A chain over this memory to build one write in ([com.ditchoom.io.write] with a builder); sealed, its runs leave as they are. */
    fun chain(): ChainedWriteBuffer = ChainedWriteBuffer(pool)

    /** [value] encoded, ready to read; what [encoder] throws is thrown unchanged. */
    fun <T> encoded(
        value: T,
        encoder: Encoder<T>,
    ): PlatformBuffer {
        var size =
            encoder.wireSize(value, EncodeContext.Empty).likely.toIntClamped()
        while (true) {
            val buffer = take(size)
            val writer = GapZeroingWriter.over(buffer)
            try {
                // The pool's memory holds another value's bytes: the writer zeroes any gap the encoder leaves.
                encoder.encode(writer, value, EncodeContext.Empty)
            } catch (overflow: BufferOverflowException) {
                val had = buffer.capacity
                giveBack(buffer)
                if (had > LARGEST / 2) throw overflow
                size = had * 2
                continue
            } catch (thrown: Throwable) {
                giveBack(buffer)
                throw thrown
            } finally {
                GapZeroingWriter.release(writer)
            }
            buffer.resetForRead()
            return buffer
        }
    }

    private companion object {
        const val LARGEST = 1 shl 30
        val STAGING_BYTES = 4.KiB
    }
}
