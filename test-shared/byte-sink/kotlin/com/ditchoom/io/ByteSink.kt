package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import kotlin.time.Duration

/**
 * The write half of a scripted stream in a test: whole owned buffers, a partial write, a typed answer. The tests' own contract, not the
 * library's: a connection or a stream of the library is written with [ByteOut]'s `write`.
 */
interface ByteSink {
    val isOpen: Boolean

    /** The deadline a [writeAvailable] without one waits. */
    val writePolicy: Deadline

    /**
     * Writes what the sink takes of [buffer] now, waiting at most [deadline] for room. The sink borrows [buffer] for the call and never frees it, so a sink
     * that queues instead of transmitting copies. The cursor moves past the bytes taken: that is where a partial write's
     * remainder starts. A buffer with nothing remaining takes nothing and answers [WriteResult.NothingToWrite];
     * [writeFully] never writes one.
     */
    suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult

    /** [writeAvailable] within [writePolicy]. */
    suspend fun writeAvailable(buffer: ReadBuffer): WriteResult = writeAvailable(buffer, writePolicy.toDuration())

    /**
     * Writes [buffers] in order within [deadline], each one whole before the next ([writeFully]): a partial write must
     * not leave a hole between a header and its payload.
     */
    suspend fun writeGathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Outcome<BytesWritten, Failure> {
        var total = 0
        for (buf in buffers) {
            val taken = buf.remaining() // writeFully takes all of it
            val result = writeFully(buf, deadline)
            result.fold({ total += taken }, { return Outcome.failed(it) })
        }
        return Outcome.ok(BytesWritten(total))
    }

    /** Gather-writes [buffers] within [writePolicy]. */
    suspend fun writeGathered(buffers: List<ReadBuffer>): Outcome<BytesWritten, Failure> = writeGathered(buffers, writePolicy.toDuration())

    /** Finishes the send side so the peer sees the end of it. Idempotent; a sink with nothing to announce does nothing. */
    suspend fun close() {}
}
