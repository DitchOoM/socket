package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Outcome
import kotlin.time.Duration

/**
 * The write half of a byte stream: [writePolicy] is a `val`, the explicit-deadline overloads are abstract and the others use the policy.
 * Reads are [ByteIn]'s, scoped, and never an owned copy.
 */
@MustUseReturnValues
interface ByteSink {
    val isOpen: Boolean

    /** The deadline a [writeAvailable] without one waits. */
    val writePolicy: Deadline

    /**
     * A message was sent: lets the others on the caller's thread run when it is time ([ScopedSends.turnDue]). By what writes a message whole
     * ([writeFully], [writeGathered]), never by [writeAvailable], which may be given a part of one.
     */
    @InternalIoApi
    suspend fun afterMessage() {}

    /**
     * Writes what the sink takes of [buffer] now, waiting at most [deadline] for room: the transports' and packers' partial
     * write, never the public verb (`write` always writes all of it). The sink borrows [buffer] for the call and never frees it, so a sink
     * that queues instead of transmitting copies. The cursor moves past the bytes taken: that is where a partial write's
     * remainder starts. A buffer with nothing remaining takes nothing and answers [WriteResult.NothingToWrite];
     * [writeFully] never writes one.
     */
    @InternalIoApi
    suspend fun writeAvailable(
        buffer: ReadBuffer,
        deadline: Duration,
    ): WriteResult

    /** [writeAvailable] within [writePolicy]. */
    @InternalIoApi
    suspend fun writeAvailable(buffer: ReadBuffer): WriteResult = writeAvailable(buffer, writePolicy.toDuration())

    /**
     * Writes [buffers] in order within [deadline], each one whole before the next ([writeFully]): a partial write must
     * not leave a hole between a header and its payload.
     */
    suspend fun writeGathered(
        buffers: List<ReadBuffer>,
        deadline: Duration,
    ): Outcome<BytesWritten> {
        var total = 0
        for (buf in buffers) {
            val taken = buf.remaining() // drained takes all of it
            val result = drained(buf, deadline)
            result.fold({ total += taken }, { return Outcome.failed(it) })
        }
        afterMessage()
        return Outcome.ok(BytesWritten(total))
    }

    /** Gather-writes [buffers] within [writePolicy]. */
    suspend fun writeGathered(buffers: List<ReadBuffer>): Outcome<BytesWritten> = writeGathered(buffers, writePolicy.toDuration())

    /** Finishes the send side so the peer sees the end of it. Idempotent; a sink with nothing to announce does nothing. */
    suspend fun close() {}
}

/**
 * A stream half that resets with an application code, which the peer sees as `End.PeerReset(code)`. Not a stream of its own:
 * it mixes onto whichever direction the stream has.
 */
@SubclassOptInRequired(InternalIoApi::class)
interface Resettable {
    /** Aborts the stream with [errorCode]. Idempotent; reads and writes then fail as after a close. */
    suspend fun reset(errorCode: Long)
}
