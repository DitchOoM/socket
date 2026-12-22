@file:OptIn(ExperimentalForeignApi::class)

package com.ditchoom.file

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.file.native.ditchoom_file_read_cached
import com.ditchoom.outcome.Outcome
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import platform.posix.EAGAIN
import platform.posix.EINVAL
import platform.posix.ENOSYS
import platform.posix.EOPNOTSUPP
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference

internal actual fun readsOf(handle: PosixHandle): Reads =
    CacheFirst(handle, RingReads(handle, LaneReads(handle), ProcessRing), KernelCache)

/** Reads of a file that never wait for the drive. */
internal fun interface CachedReads {
    /** What is in memory of the [count] bytes at [at]: how many came [into], 0 at the end of the file, or the negative `errno`. */
    fun read(
        fd: Int,
        at: Long,
        into: CPointer<ByteVar>?,
        count: Int,
    ): Long
}

private object KernelCache : CachedReads {
    override fun read(
        fd: Int,
        at: Long,
        into: CPointer<ByteVar>?,
        count: Int,
    ): Long = ditchoom_file_read_cached(fd, into, count.toLong(), at)
}

/**
 * A read takes what the page cache holds where it is asked for, on the caller's thread, which never waits for the drive that way, as a
 * socket's read takes what has arrived. Only what is not there goes to [misses].
 *
 * A read of more than [IN_PLACE] goes to [misses] whole: the copy itself would keep the caller's thread too long.
 */
internal class CacheFirst(
    private val handle: PosixHandle,
    private val misses: Reads,
    private val cache: CachedReads,
) : Reads {
    /** Whether the file's volume and this kernel answer a cached read at all. */
    private enum class Asking { Worthwhile, Pointless }

    private val asking = AtomicReference(Asking.Worthwhile)

    // Reads in place since the caller last gave its thread away; many callers may read one file at once.
    private val inPlace = AtomicInt(0)

    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt> {
        if (into.remaining() > IN_PLACE || asking.load() == Asking.Pointless) return misses.read(at, into)
        // A read that never suspends would neither see a cancellation nor let anybody else on the thread.
        if (inPlace.addAndFetch(1) % READS_IN_A_ROW == 0) yield() else currentCoroutineContext().ensureActive()
        val before = into.position()
        val ended = handle.use { fd -> fromCache(fd, at, into) }
        val got = into.position() - before
        return ended.fold({ way ->
            when (way) {
                Ended.Done -> Outcome.ok(if (got == 0) ReadAt.End else ReadAt.got(got))
                Ended.Missing -> rest(at, into, got)
            }
        }, { Outcome.failed(it) })
    }

    private enum class Ended {
        /** The room is full, or the file ends here. */
        Done,

        /** The next byte is not in memory. */
        Missing,
    }

    private fun fromCache(
        fd: Int,
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<Ended> {
        var place = at.fromStart
        while (into.hasRemaining()) {
            val got = answerOf(into) { address, room -> cache.read(fd, place, address, room) }
            when {
                got > 0 -> place += got
                got == 0L -> return Outcome.ok(Ended.Done)
                else -> {
                    // Old kernels and some volumes have no such call: what is wrong with the read, if anything, the plain one says.
                    if (got.toInt() in listOf(-EOPNOTSUPP, -ENOSYS, -EINVAL)) asking.store(Asking.Pointless)
                    return Outcome.ok(Ended.Missing)
                }
            }
        }
        return Outcome.ok(Ended.Done)
    }

    /** Reads on after the [got] bytes that were in memory. A failure there is the next read's to meet when this one has bytes to answer. */
    private suspend fun rest(
        at: FilePosition,
        into: WriteBuffer,
        got: Int,
    ): Outcome<ReadAt> {
        val more = misses.read(at + got.bytes, into)
        return if (got == 0) more else Outcome.ok(ReadAt.got(got + more.fold({ it.count }, { 0 })))
    }

    private companion object {
        const val IN_PLACE = 1024 * 1024
        const val READS_IN_A_ROW = 64
    }
}
