@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.withNativeAddress
import com.ditchoom.file.native.ditchoom_file_writev
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toCPointer
import platform.posix.EINTR
import platform.posix.iovec

/** What a gather write stored: [bytes], and the `errno` that ended it, 0 when it stored everything. */
internal class Gathered(
    val bytes: ByteCount,
    val failed: Int,
)

/** Writes every remaining byte of each of [from] to [fd], in order, moving their positions past what was stored. */
internal fun gatherAll(
    fd: Int,
    from: List<ReadBuffer>,
): Gathered =
    memScoped {
        val vectors = allocArray<iovec>(minOf(from.size, MOST_VECTORS).coerceAtLeast(1))
        var done = 0L
        var first = 0
        while (true) {
            while (first < from.size && !from[first].hasRemaining()) first++
            if (first == from.size) break
            val wrote = gatherOnce(fd, from, first, vectors, count = 0, size = 0L, pinned = 0)
            if (wrote < 0) {
                if (wrote == -EINTR.toLong()) continue
                return@memScoped Gathered(done.bytes, (-wrote).toInt())
            }
            done += wrote
            var left = wrote
            var at = first
            while (left > 0) {
                val buffer = from[at++]
                val step = minOf(left, buffer.remaining().toLong()).toInt()
                buffer.position(buffer.position() + step)
                left -= step
            }
        }
        Gathered(done.bytes, 0)
    }

/**
 * One `writev` of the buffers from [next] on, as many as fit one call. The memory of every one must stay where it is until the call returns:
 * native memory does, and an array is pinned by the call of this function that holds it, which then goes on with the rest inside.
 * Answers what `writev` stored, or the negative `errno`.
 */
private fun gatherOnce(
    fd: Int,
    from: List<ReadBuffer>,
    next: Int,
    vectors: CArrayPointer<iovec>,
    count: Int,
    size: Long,
    pinned: Int,
): Long {
    var index = next
    var used = count
    var bytes = size
    while (index < from.size && used < MOST_VECTORS && (used == 0 || bytes + from[index].remaining() <= MOST_BYTES)) {
        val buffer = from[index++]
        if (!buffer.hasRemaining()) continue
        if (buffer.nativeMemoryAccess == null) {
            if (pinned == MOST_PINNED) break
            return buffer.withNativeAddress { address, length ->
                vectors[used].iov_base = address.toCPointer()
                vectors[used].iov_len = length.convert()
                gatherOnce(fd, from, index, vectors, used + 1, bytes + length, pinned + 1)
            }
        }
        buffer.withNativeAddress { address, length ->
            vectors[used].iov_base = address.toCPointer()
            vectors[used].iov_len = length.convert()
            bytes += length
        }
        used++
    }
    return ditchoom_file_writev(fd, vectors, used)
}

/** `IOV_MAX` on Linux and Apple. */
private const val MOST_VECTORS = 1024

/** Apple refuses a gather of more than `INT_MAX` bytes. */
private const val MOST_BYTES = 1L shl 30

/** Each pinned array is a stack frame. */
private const val MOST_PINNED = 64
