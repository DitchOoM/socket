@file:MustUseReturnValues

package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.file.path.FilePath
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import kotlin.jvm.JvmInline

/**
 * The scope of `fs.read(path) { }`: the file opened to read, for as long as the block runs. Reads name their position, so
 * there is no shared cursor and one scope is safe from many coroutines at once. For a stream from a position, with every
 * [com.ditchoom.io.ByteIn] verb, use [reader]. After the block the scope is inert: every call answers [FileFailure.Closed].
 */
@ExperimentalIoApi
@IoDsl
@SubclassOptInRequired(InternalIoApi::class)
interface ReadScope {
    /** The path the file was opened at. */
    val path: FilePath

    /** The memory the file system was given ([FileSystem.withBufferFactory]): what [reader] and a lent [read] take their chunks from. */
    @InternalIoApi
    val bufferFactory: BufferFactory

    /** The file's size now. */
    suspend fun size(): Outcome<ByteCount, FileNotRead>

    /**
     * Reads at [at] into the room [into] has left (position to limit), moving its position past what was read. May read less than the
     * room; reads nothing at or past the end, which is [ReadAt.End]. With no room left it reads nothing and says [ReadAt.NoRoom], which
     * is not the end of the file: the file is not asked.
     */
    suspend fun read(
        at: FilePosition,
        into: WriteBuffer,
    ): Outcome<ReadAt, FileNotRead>

    /**
     * The next [want] bytes of a stream at [at], read into a chunk from [memory] that the caller owns and frees: ready to read, or
     * [FileFailure.EndOfFile] at the end. An engine may read the following chunk ahead once it sees two reads in
     * sequence; the default reads just this one.
     */
    @InternalIoApi
    suspend fun readChunk(
        at: FilePosition,
        want: Int,
        memory: BufferFactory,
    ): Outcome<PlatformBuffer, FileNotRead> = plainChunk(this, at, want, memory)

    /**
     * Releases the file once the block is over; the scope answers [FileFailure.Closed] after. The file is let go either way: a failure is
     * what the system said about it. Only the first call can fail.
     */
    @InternalIoApi
    suspend fun close(): Outcome<Unit, FileNotClosed>
}

/**
 * The scope of `fs.write(path) { }` and `fs.replace(path, durability) { }`: the file opened to read and to write at any
 * position. A write past the end extends the file; the gap reads as zeros. Positioned writes from many coroutines are safe as
 * long as they do not overlap.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalIoApi::class)
interface WriteScope : ReadScope {
    /**
     * Writes every remaining byte of [from] at [at], moving its position past them, and answers how many. A write that cannot
     * finish answers why ([FileFailure.NoSpace] says how many bytes of it were stored): a short write is never an answer.
     */
    suspend fun write(
        at: FilePosition,
        from: ReadBuffer,
    ): Outcome<ByteCount, FileNotWritten>

    /** Writes each of [from] in order, one after another from [at], as one gather write where the engine has one. */
    suspend fun write(
        at: FilePosition,
        from: List<ReadBuffer>,
    ): Outcome<ByteCount, FileNotWritten> {
        var place = at
        for (buffer in from) place += write(place, buffer).fold({ it }, { return Outcome.failed(it) })
        return Outcome.ok(place - at)
    }

    /** Cuts the file to [to] bytes, or extends it with zeros. */
    suspend fun truncate(to: ByteCount): Outcome<Unit, FileNotWritten>

    /**
     * Makes what was written [durability] durable before it answers, and answers the level it reached: at least the one asked for.
     * [Durability.InSystem] answers at once. A volume that keeps less is [FileFailure.NotDurable], and the file goes on. A sync that fails is
     * [FileFailure.SyncFailed], and final for this open file.
     */
    suspend fun sync(durability: Durability): Outcome<Durability, FileNotSynced>
}

/**
 * The scope of `fs.append(path) { }`: the file opened to add to its end. Each [append] lands whole, after every append before
 * it, wherever other writers have been: what a log, a journal or a message store needs, and all it can do.
 */
@ExperimentalIoApi
@IoDsl
@SubclassOptInRequired(InternalIoApi::class)
interface AppendScope {
    /** The path the file was opened at. */
    val path: FilePath

    /**
     * Adds every remaining byte of [from] at the end, moving its position past them, made [durability] durable before it
     * answers. Answers where it landed. When its bytes landed, all or some, and what was asked for was not reached, the failure is
     * [FileFailure.AppendFailed], which says where they are.
     */
    suspend fun append(
        from: ReadBuffer,
        durability: Durability = Durability.InSystem,
    ): Outcome<FilePosition, FileNotAppended>

    /**
     * Adds every remaining byte of each of [from], in order, at the end, as one gather write (`writev`): the buffers are not copied
     * together, their positions move past what was stored, and one sync makes all of them [durability] durable before it answers.
     * Answers where the first byte landed. A write the system cut short is finished here; when it cannot be, the failure is
     * [FileFailure.AppendFailed] with the bytes of the whole call that were stored. A crash in between can leave any beginning of the
     * bytes in the file, so a reader must be able to tell a whole record from a cut one.
     */
    suspend fun append(
        from: List<ReadBuffer>,
        durability: Durability = Durability.InSystem,
    ): Outcome<FilePosition, FileNotAppended>

    /**
     * Makes what was appended [durability] durable before it answers, and answers the level it reached: at least the one asked for.
     * [Durability.InSystem] answers at once. A volume that keeps less is [FileFailure.NotDurable], and the file goes on. A sync that fails is
     * [FileFailure.SyncFailed], and final for this open file.
     */
    suspend fun sync(durability: Durability): Outcome<Durability, FileNotSynced>

    /**
     * Releases the file once the block is over; the scope answers [FileFailure.Closed] after. The file is let go either way: a failure is
     * what the system said about it. Only the first call can fail.
     */
    @InternalIoApi
    suspend fun close(): Outcome<Unit, FileNotClosed>
}

/**
 * What one positioned read found: some bytes, the end of the file, or no room to read into. One number, so a read allocates nothing to say it.
 */
@ExperimentalIoApi
@JvmInline
value class ReadAt private constructor(
    private val raw: Int,
) {
    /** Whether the read was at or past the end, and so read nothing. A read with no room is not. */
    val isEnd: Boolean get() = raw < 0

    /** How many bytes were read: zero at the end, and with no room. */
    val count: Int get() = if (raw < 0) 0 else raw

    override fun toString(): String =
        when {
            raw < 0 -> "ReadAt.End"
            raw == 0 -> "ReadAt.NoRoom"
            else -> "ReadAt($raw)"
        }

    companion object {
        /** The read began at or past the end of the file. */
        val End: ReadAt = ReadAt(-1)

        /** The buffer had no room left, so nothing was asked of the file: neither bytes nor the end. */
        val NoRoom: ReadAt = ReadAt(0)

        /** A read of [count] bytes, which is at least one: a read of none is [End] or [NoRoom]. */
        fun got(count: Int): ReadAt {
            require(count > 0) { "a read that found bytes found at least one, was $count" }
            return ReadAt(count)
        }
    }
}
