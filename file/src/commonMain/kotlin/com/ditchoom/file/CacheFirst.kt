package com.ditchoom.file

import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.yield
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.jvm.JvmInline

/** How the bytes of one open file are read into memory the system can be given. */
internal fun interface Reads {
    suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt, Failure>
}

/**
 * What a read that never waits for the drive answered: bytes, or one of the answers named here. None of them is the end of the file: a read
 * that does not wait cannot know it (Linux 5.9 and 5.10 answer 0 to such a read of a file that goes on), so only a read that waits tells it.
 */
@JvmInline
internal value class FromCache private constructor(
    private val answer: Int,
) {
    /** How many bytes came; 0 for every other answer. */
    val count: Int get() = answer.coerceAtLeast(0)

    companion object {
        /** No byte, and no word about the end: the read had nothing to give. The plain read finds out why. */
        val NoBytes = FromCache(0)

        /** The next byte is not in memory, or the read met something the plain one is to tell. */
        val Missing = FromCache(-1)

        /** This file's volume, or this system, has no such read. */
        val Unsupported = FromCache(-2)

        /** The library of this system's reads was not found: there are none, and that is not the volume's doing. */
        val NoLibrary = FromCache(-4)

        /** The file is closed. */
        val Closed = FromCache(-3)

        /** [count] bytes, at least one. */
        fun got(count: Int): FromCache = FromCache(count)
    }
}

/** Reads of one open file that never wait for the drive. */
internal fun interface CachedReads {
    /** Reads what is in memory at [at] into the room [into] has left, and moves its position past it. */
    fun read(
        at: Long,
        into: WriteBuffer,
    ): FromCache
}

/**
 * A read takes what the page cache holds where it is asked for, on the caller's thread, which never waits for the drive that way, as a
 * socket's read takes what has arrived. Only what is not there goes to [misses].
 *
 * A read of more than [inPlace] bytes goes to [misses] whole: the copy itself would keep the caller's thread too long.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class CacheFirst(
    private val cache: CachedReads,
    private val misses: Reads,
    private val inPlace: Int,
) : Reads {
    /** Whether the file's volume and this system answer a cached read at all: found out by the first one, for as long as the file is open. */
    private enum class Asking { Worthwhile, Pointless }

    private val asking = AtomicReference(Asking.Worthwhile)

    // Reads in place since the caller last gave its thread away; many callers may read one file at once.
    private val inARow = AtomicInt(0)

    // Nothing here but calls in the last place, so a read that finds everything in memory makes no continuation.
    override suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt, Failure> {
        // A full buffer is no end of the file, and no read at all.
        if (!into.hasRemaining()) return Outcome.ok(ReadAt.NoRoom)
        if (into.remaining() > inPlace || asking.load() == Asking.Pointless) return misses.read(at, into)
        // A read that never suspends would neither see a cancellation nor let anybody else on the thread.
        if (inARow.addAndFetch(1) % READS_IN_A_ROW == 0) return afterTheOthers(at, into)
        currentCoroutineContext().ensureActive()
        return here(at, into)
    }

    private suspend fun afterTheOthers(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt, Failure> {
        yield()
        return here(at, into)
    }

    private suspend fun here(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt, Failure> {
        var got = 0
        while (into.hasRemaining()) {
            val answer = cache.read(at.fromStart + got, into)
            got += answer.count
            when (answer) {
                // Nothing more in memory, and that may be all there is: a short read, which the caller's next one goes on from. The first
                // of those is the plain read's to answer, since only it knows the end.
                FromCache.NoBytes -> return if (got == 0) misses.read(at, into) else Outcome.ok(ReadAt.got(got))
                // What is wrong with the read, if anything, the plain one says.
                FromCache.Unsupported, FromCache.NoLibrary -> asking.store(Asking.Pointless)
                // The next read meets it when this one has bytes to answer.
                FromCache.Closed -> return if (got == 0) Outcome.failed(FileFailure.Closed) else Outcome.ok(ReadAt.got(got))
                FromCache.Missing -> {}
                else -> continue
            }
            return if (got == 0) misses.read(at, into) else rest(at, into, got)
        }
        return Outcome.ok(ReadAt.got(got))
    }

    /** Reads on after the [got] bytes that were in memory. A failure there is the next read's to meet. */
    private suspend fun rest(
        at: FilePosition,
        into: WriteBuffer,
        got: Int,
    ): Outcome<ReadAt, Failure> = Outcome.ok(ReadAt.got(got + misses.read(at + got.bytes, into).fold({ it.count }, { 0 })))

    private companion object {
        const val READS_IN_A_ROW = 64
    }
}
