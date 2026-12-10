package com.ditchoom.transport.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.InternalSocketApi
import kotlin.time.Duration

/** What a link's scoped reads take their bytes from: one caller at a time. */
@InternalSocketApi
interface ChunkReads {
    /**
     * The next bytes without waiting: a [ReadBuffer] of them, the [Throwable] the link's read ended with, or [NotNow],
     * after which [next] is called. As one reference, not a sealed result, so a read that finds bytes allocates nothing.
     */
    fun now(): Any = NotNow

    /** The next bytes, waiting at most [deadline]; throws as the link's reads do. */
    suspend fun next(deadline: Duration): Outcome<ReadBuffer>

    /** After [next] was cancelled: the bytes it had got by then, once; empty when none. */
    fun late(): ReadBuffer = ReadBuffer.EMPTY_BUFFER

    /** A buffer [now], [next] or [late] answered is done with. Called once for each. */
    fun giveBack(bytes: ReadBuffer) = bytes.freeIfNeeded()
}

/** A read or a send cannot finish without waiting. */
@InternalSocketApi
object NotNow

/** The bytes a link's owned read ([read]) answers, freed once read. */
@InternalSocketApi
class OwnedChunks(
    private val read: suspend (Duration) -> Outcome<ReadBuffer>,
) : ChunkReads {
    override suspend fun next(deadline: Duration): Outcome<ReadBuffer> = read(deadline)
}
