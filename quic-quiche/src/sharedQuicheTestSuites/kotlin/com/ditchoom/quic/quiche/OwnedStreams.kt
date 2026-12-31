package com.ditchoom.quic.quiche

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ByteSink
import com.ditchoom.io.Deadline
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.time.Duration

// Test doubles script and record whole owned buffers (a peer's reads are scripted, a transport's writes are recorded), which the
// library's scoped reads never hand out. These are the doubles' own small contract, not a library API: the library has no owned read.

/** The read half of a double: each read answers an owned chunk, or why there is none. */
interface OwnedSource {
    val isOpen: Boolean
    val readPolicy: Deadline

    suspend fun read(deadline: Duration): Outcome<ReadBuffer, Failure>

    suspend fun read(): Outcome<ReadBuffer, Failure> = read(readPolicy.toDuration())
}

/** A duplex double: [OwnedSource] and the library's [ByteSink]. */
interface OwnedStream :
    OwnedSource,
    ByteSink {
    override suspend fun close()
}

/** A double whose send side finishes apart from its read side. */
interface OwnedHalfCloseable : OwnedStream {
    suspend fun finishWriting()
}

/** Frees the buffer of an owned read that got bytes; nothing to free for an end or a deadline. */
fun Outcome<ReadBuffer, Failure>.freeIfData() {
    fold({ it.freeIfNeeded() }, {})
}
