@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.buffer.withNativeAddress
import com.ditchoom.file.native.ditchoom_file_writev
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CArrayPointer
import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.Pinned
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pin
import kotlinx.cinterop.toCPointer
import platform.posix.EINTR
import platform.posix.SEEK_CUR
import platform.posix.SEEK_END
import platform.posix.iovec
import platform.posix.lseek

/** What a gather write stored: [bytes], the first of them at [landed], and the `errno` that ended it, 0 when it stored everything. */
internal class Gathered(
    val landed: FilePosition,
    val bytes: ByteCount,
    val failed: Int,
)

/**
 * Where the last write to [fd], of [written] bytes, began. The descriptor's own cursor stands right behind that write, wherever other
 * writers have added to the file since; the file's size may be theirs. For a descriptor only one call writes to at a time.
 */
internal fun lastWriteBegan(
    fd: Int,
    written: Long,
): FilePosition = FilePosition.endOf(lseek(fd, 0, SEEK_CUR).coerceAtLeast(0L).bytes).backBy(written.bytes)

/** Writes every remaining byte of each of [from] to the end of [fd], in order, moving their positions past what was stored. */
internal fun gatherAll(
    fd: Int,
    from: List<ReadBuffer>,
): Gathered =
    memScoped {
        val vectors = allocArray<iovec>(minOf(from.size, MOST_VECTORS).coerceAtLeast(1))
        var landed = FilePosition.Start
        var done = 0L
        var first = 0
        while (true) {
            while (first < from.size && !from[first].hasRemaining()) first++
            if (first == from.size) break
            val wrote = gatherOnce(fd, from, first, vectors)
            if (wrote < 0) {
                if (wrote == -EINTR.toLong()) continue
                return@memScoped Gathered(landed, done.bytes, (-wrote).toInt())
            }
            if (done == 0L) landed = lastWriteBegan(fd, wrote)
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
        if (done == 0L) landed = FilePosition.endOf(lseek(fd, 0, SEEK_END).coerceAtLeast(0L).bytes)
        Gathered(landed, done.bytes, 0)
    }

/**
 * One `writev` of the buffers of [from] from the one at [first] on, as many as fit one call. The memory of every one stays where it is until
 * the call returns: native memory does by itself, an array is pinned. A buffer that is neither (a view over several) ends the
 * gather before it, and goes out alone through the copy [withNativeAddress] makes of it. Answers what was stored, or the
 * negative `errno`.
 */
private fun gatherOnce(
    fd: Int,
    from: List<ReadBuffer>,
    first: Int,
    vectors: CArrayPointer<iovec>,
): Long {
    val pins = ArrayList<Pinned<*>>()
    var used = 0
    var bytes = 0L

    fun add(
        address: COpaquePointer,
        length: Int,
    ) {
        vectors[used].iov_base = address
        vectors[used].iov_len = length.convert()
        used++
        bytes += length
    }
    try {
        for (i in first until from.size) {
            val buffer = from[i]
            val length = buffer.remaining()
            if (length == 0) continue
            if (used == MOST_VECTORS || (used > 0 && bytes + length > MOST_BYTES)) break
            val native = buffer.nativeMemoryAccess
            val managed = buffer.managedMemoryAccess
            when {
                native != null -> add((native.nativeAddress + buffer.position()).toCPointer<ByteVar>()!!, length)
                managed != null -> {
                    val pin = managed.backingArray.pin()
                    pins += pin
                    add(pin.addressOf(managed.arrayOffset + buffer.position()), length)
                }
                used > 0 -> break
                else ->
                    return buffer.withNativeAddress { address, _ ->
                        add(address.toCPointer<ByteVar>()!!, length)
                        ditchoom_file_writev(fd, vectors, used)
                    }
            }
        }
        return ditchoom_file_writev(fd, vectors, used)
    } finally {
        for (pin in pins) pin.unpin()
    }
}

/** `IOV_MAX` on Linux and Apple. */
private const val MOST_VECTORS = 1024

/** Apple refuses a gather of more than `INT_MAX` bytes. */
private const val MOST_BYTES = 1L shl 30
