package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.bytes
import com.ditchoom.quic.quiche.core.udp.NativeBytes

/**
 * The [length] bytes of this memory from [offset] as an array: one copy of the whole range, where a byte at a time costs a call, a
 * bounds check and a box each on the native debug binary (it was 15 % of a virtual test's time, and the same again to put them back).
 */
internal fun NativeBytes.toByteArray(
    offset: Int,
    length: Int,
): ByteArray = ByteArray(length).also { if (length > 0) UnsafeMemory.copyMemoryToArray(address + offset, it, 0, length) }

/** A buffer of [size] bytes, each the low byte of its index, ready to read: written as one array, not one byte at a time. */
internal fun patterned(size: Int): com.ditchoom.buffer.PlatformBuffer =
    com.ditchoom.buffer.pool.BufferPool.io
        .allocate(size.bytes)
        .apply {
            writeBytes(ByteArray(size) { it.toByte() }, 0, size)
            resetForRead()
        }
