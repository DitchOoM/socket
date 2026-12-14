@file:OptIn(RawPoolApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferOverflowException
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.io.InternalIoApi

/**
 * Buffers that never leave the library, shared by every link that was given the same [memory]: a value is encoded into
 * one to be sent, and a frame that spans reads is put together in one. Taken and given back on any thread. When [memory]
 * is a [BufferPool] the buffers go through its raw take and give-back (no wrapper, no allocation once warm); any other
 * factory allocates and frees.
 */
@InternalIoApi class Staging(
    private val memory: BufferFactory,
) {
    private val pool: BufferPool? = memory as? BufferPool

    /** A write-ready buffer of at least [size] bytes; back with [giveBack], once. */
    fun take(size: Int): PlatformBuffer = pool?.acquireRaw(size.bytes) ?: memory.allocate(size.bytes)

    fun giveBack(buffer: PlatformBuffer) {
        if (pool != null) pool.releaseRaw(buffer) else buffer.freeNativeMemory()
    }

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
    }
}
