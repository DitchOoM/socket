package com.ditchoom.io.chunk

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.decode.LoopFrameAsk
import com.ditchoom.outcome.Outcome
import kotlin.time.Duration

/** What a link's scoped reads take their bytes from: one caller at a time. */
@InternalIoApi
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

    /**
     * The reader's, just before a [next] that waits for a frame: [ask] (null when the wait is for something else, or ends) may be
     * offered the bytes by the thread that reads them, which decodes a small whole frame there; see [LoopFrameAsk]. A source
     * with no thread of its own to decode on ignores it.
     */
    fun placing(ask: LoopFrameAsk?) {}

    /** Whether [placing] does anything: a link whose receives are never offered a frame makes no ask. */
    val placesFrames: Boolean get() = false

    /** A buffer [now], [next] or [late] answered is done with. Called once for each. */
    fun giveBack(bytes: ReadBuffer) = bytes.freeIfNeeded()
}

/** A read or a send cannot finish without waiting. */
@InternalIoApi
object NotNow

/** The bytes a link's owned read ([read]) answers, freed once read. */
@InternalIoApi
class OwnedChunks(
    private val read: suspend (Duration) -> Outcome<ReadBuffer>,
) : ChunkReads {
    override suspend fun next(deadline: Duration): Outcome<ReadBuffer> = read(deadline)
}
