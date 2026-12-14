package com.ditchoom.io.chunk

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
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

    /**
     * The next bytes, waiting at most [deadline]; throws as the link's reads do. The answer is an `Outcome<ReadBuffer>`
     * erased with [erased]: a [ReadBuffer] or the [Failure]. A suspend function that returns an inline class is never a
     * tail call, so its caller kept a continuation of its own for every wait; a plain reference is one.
     */
    suspend fun next(deadline: Duration): Any

    /** After [next] was cancelled: the bytes it had got by then, once; empty when none. */
    fun late(): ReadBuffer = ReadBuffer.EMPTY_BUFFER

    /** A buffer [now], [next] or [late] answered is done with. Called once for each. */
    fun giveBack(bytes: ReadBuffer) = bytes.freeIfNeeded()
}

/** An `Outcome<ReadBuffer>` as [ChunkReads.next] answers it: the [ReadBuffer], or the [Failure], with nothing boxed. */
@InternalIoApi
@Suppress("NOTHING_TO_INLINE") // inlined so the Outcome is never boxed
inline fun Outcome<ReadBuffer>.erased(): Any = fold({ it }, { it })

/** What [ChunkReads.next] answered, as the `Outcome<ReadBuffer>` it erases. */
@InternalIoApi
fun outcomeOf(answer: Any): Outcome<ReadBuffer> =
    when (answer) {
        is ReadBuffer -> Outcome.ok(answer)
        is Failure -> Outcome.failed(answer)
        else -> error("a chunk read answers a buffer or a failure, not $answer")
    }

/** A read or a send cannot finish without waiting. */
@InternalIoApi
object NotNow

/** The bytes a link's owned read ([read]) answers, freed once read. */
@InternalIoApi
class OwnedChunks(
    private val read: suspend (Duration) -> Outcome<ReadBuffer>,
) : ChunkReads {
    override suspend fun next(deadline: Duration): Any = read(deadline).erased()
}
