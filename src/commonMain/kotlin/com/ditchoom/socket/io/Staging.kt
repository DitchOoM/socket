@file:OptIn(RawPoolApi::class)

package com.ditchoom.socket.io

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
        // An exact size is what is sent; a hint is only a guess, so the whole buffer is what the value might fill.
        val wire = encoder.wireSize(value, EncodeContext.Empty)
        var size = wire.fold(exact = { it }, unknown = { encoder.sizeHint(value, EncodeContext.Empty) })
        var zeroFirst = wire.fold(exact = { it }, unknown = { Int.MAX_VALUE })
        while (true) {
            val buffer = take(size)
            try {
                zeroed(buffer, zeroFirst)
                encoder.encode(buffer, value, EncodeContext.Empty)
            } catch (overflow: BufferOverflowException) {
                val had = buffer.capacity
                giveBack(buffer)
                if (had > LARGEST / 2) throw overflow
                size = had * 2
                zeroFirst = Int.MAX_VALUE
                continue
            } catch (thrown: Throwable) {
                giveBack(buffer)
                throw thrown
            }
            buffer.resetForRead()
            return buffer
        }
    }

    /**
     * The pool's memory holds what the last value (another link's) left. An encoder may move past bytes it never writes
     * (a seek forward, a byte set past the position), and what lies there is sent, so the first [size] bytes, the value's
     * own size, start as zeros.
     */
    private fun zeroed(
        buffer: PlatformBuffer,
        size: Int,
    ) {
        buffer.setLimit(minOf(size, buffer.capacity))
        buffer.fill(0.toByte())
        buffer.resetForWrite()
    }

    private const val LARGEST = 1 shl 30
}
