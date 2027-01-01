package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.quiche.core.udp.NativeBytes

/**
 * The [length] bytes of this memory from [offset] as an array, a word at a time: a byte at a time cost a call, a bounds check and a box
 * each on the native debug binary (it was 15 % of a virtual test's time). Android has no block copy from memory to an array
 * (`UnsafeMemory.copyMemoryToArray` throws there), and a word is read at a multiple of its size only, as 32-bit ARM wants it.
 */
internal fun NativeBytes.toByteArray(
    offset: Int,
    length: Int,
): ByteArray {
    val out = ByteArray(length)
    var k = 0
    while (k < length) {
        if (length - k >= WORD && (address + offset + k) % WORD == 0L) {
            val word = longAt(offset + k)
            for (j in 0 until WORD) out[k + j] = (word ushr (Byte.SIZE_BITS * j)).toByte()
            k += WORD
        } else {
            out[k] = byteAt(offset + k).toByte()
            k++
        }
    }
    return out
}

private const val WORD = 8

/** A buffer of [size] bytes, each the low byte of its index, ready to read: written as one array, not one byte at a time. */
internal fun patterned(size: Int): com.ditchoom.buffer.PlatformBuffer =
    com.ditchoom.buffer.pool.BufferPool.io
        .allocate(size.bytes)
        .apply {
            writeBytes(ByteArray(size) { it.toByte() }, 0, size)
            resetForRead()
        }
