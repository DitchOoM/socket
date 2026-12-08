@file:OptIn(RawPoolApi::class)

package com.ditchoom.socket.internal.io

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.BufferOverflowException
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.buffer.pool.RawPoolApi
import com.ditchoom.buffer.pool.ThreadingMode
import com.ditchoom.socket.ReadBufferSource

/**
 * Buffers that never leave the library, shared by every link: a value is encoded into one to be sent, and a frame that
 * spans reads is put together in one. Taken and given back on any thread, with no allocation once warm.
 */
internal object Staging {
    private const val SMALLEST = 4 * 1024

    private val pool =
        BufferPool(threadingMode = ThreadingMode.MultiThreaded, defaultBufferSize = SMALLEST, factory = BufferFactory.Default)

    /** A write-ready buffer of at least [size] bytes; back with [giveBack], once. */
    fun take(size: Int): PlatformBuffer = pool.acquireRaw(ReadBufferSource.poolFriendlySize(size))

    fun giveBack(buffer: PlatformBuffer) = pool.releaseRaw(buffer)

    /** [value] encoded, ready to read; what [encoder] throws is thrown unchanged. */
    fun <T> encoded(
        value: T,
        encoder: Encoder<T>,
    ): PlatformBuffer {
        var size =
            encoder.wireSize(value, EncodeContext.Empty).fold(exact = { it }, unknown = { encoder.sizeHint(value, EncodeContext.Empty) })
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

    private const val LARGEST = 1 shl 30
}
