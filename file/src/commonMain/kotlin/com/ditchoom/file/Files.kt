package com.ditchoom.file

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.Outcome
import kotlin.jvm.JvmInline

/** What every open file has: the path it was opened at, and a close. */
@ExperimentalIoApi
interface OpenFile {
    val path: FilePath

    /** Releases the file. Idempotent. Calls on the handle after it answer [FileFailure.Closed]. */
    suspend fun close()
}

/**
 * A file opened to read. Reads name their position, so there is no shared cursor and one handle is safe from many
 * coroutines at once. For a stream from a position, with every [com.ditchoom.io.ByteIn] verb, use [reader].
 */
@ExperimentalIoApi
interface ReadScope : OpenFile {
    /** The file's size now. */
    suspend fun size(): Outcome<ByteCount>

    /**
     * Reads at [at] into the room [into] has left (position to limit, at least one byte), moving its position past what was
     * read. May read less than the room; reads nothing at or past the end, which is [ReadAt.End].
     */
    suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt>
}

/**
 * A file opened to read and to write at any position. A write past the end extends the file; the gap reads as zeros.
 * Positioned writes from many coroutines are safe as long as they do not overlap.
 */
@ExperimentalIoApi
interface WriteScope : ReadScope {
    /**
     * Writes every remaining byte of [from] at [at], moving its position past them, and answers how many. A write that cannot
     * finish answers why ([FileFailure.NoSpace] says how many bytes of it were stored): a short write is never an answer.
     */
    suspend fun write(
        at: FilePosition,
        from: ReadBuffer,
    ): Outcome<ByteCount>

    /** Writes each of [from] in order, one after another from [at], as one gather write where the engine has one. */
    suspend fun write(
        at: FilePosition,
        from: List<ReadBuffer>,
    ): Outcome<ByteCount> {
        var place = at
        for (buffer in from) place += write(place, buffer).fold({ it }, { return Outcome.failed(it) })
        return Outcome.ok(place - at)
    }

    /** Cuts the file to [to] bytes, or extends it with zeros. */
    suspend fun truncate(to: ByteCount): Outcome<Unit>

    /** Makes what was written [durability] durable before it answers; [Durability.None] answers at once. */
    suspend fun sync(durability: Durability): Outcome<Unit>
}

/**
 * A file opened to add to its end. Each [append] lands whole, after every append before it, wherever other writers have
 * been: what a log, a journal or a message store needs, and all it can do.
 */
@ExperimentalIoApi
interface AppendScope : OpenFile {
    /**
     * Adds every remaining byte of [from] at the end, moving its position past them, made [durability] durable before it
     * answers. Answers where it landed.
     */
    suspend fun append(
        from: ReadBuffer,
        durability: Durability = Durability.None,
    ): Outcome<FilePosition>

    /** Makes what was appended [durability] durable before it answers; [Durability.None] answers at once. */
    suspend fun sync(durability: Durability): Outcome<Unit>
}

/**
 * What one positioned read found: some bytes, or the end of the file. One number, so a read allocates nothing to say it.
 */
@ExperimentalIoApi
@JvmInline
value class ReadAt private constructor(
    private val raw: Int,
) {
    /** Whether the read was at or past the end, and so read nothing. */
    val isEnd: Boolean get() = raw < 0

    /** How many bytes were read: zero at the end. */
    val count: Int get() = if (raw < 0) 0 else raw

    override fun toString(): String = if (raw < 0) "ReadAt.End" else "ReadAt($raw)"

    companion object {
        /** The read began at or past the end of the file. */
        val End: ReadAt = ReadAt(-1)

        /** A read of [count] bytes, which is at least one: a read of none is [End] or no read. */
        fun got(count: Int): ReadAt {
            require(count > 0) { "a read that found bytes found at least one, was $count" }
            return ReadAt(count)
        }
    }
}
