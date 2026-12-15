package com.ditchoom.io

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Outcome
import kotlin.time.Duration

/**
 * The read half of a byte stream. The only abstract read takes an explicit [Duration]; the no-argument [read] uses
 * [readPolicy], a `val` an implementation overrides (a default parameter value could not be).
 */
interface ByteSource {
    val isOpen: Boolean

    /** The deadline a [read] without one waits. */
    val readPolicy: Deadline

    /**
     * Reads the next chunk, waiting at most [deadline]. A clean end answers `End.PeerFinished`, a reset
     * `End.PeerReset(code)` and a passed deadline `DeadlinePassed`; the stream is still open after the last.
     */
    suspend fun read(deadline: Duration): Outcome<ReadBuffer>

    /** Reads the next chunk within [readPolicy]. */
    suspend fun read(): Outcome<ReadBuffer> = read(readPolicy.toDuration())
}

/**
 * The write half of a byte stream. Mirrors [ByteSource]: [writePolicy] is a `val`, the explicit-deadline overloads are
 * abstract and the others use the policy.
 */
@MustUseReturnValues
interface ByteSink {
    val isOpen: Boolean

    /** The deadline a [writeAvailable] without one waits. */
    val writePolicy: Deadline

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
            val taken = buf.remaining() // writeFully drains the buffer
            val result = writeFully(buf, deadline)
            result.fold({ total += taken }, { return Outcome.failed(it) })
        }
        return Outcome.ok(BytesWritten(total))
    }

    /** Gather-writes [buffers] within [writePolicy]. */
    suspend fun writeGathered(buffers: List<ReadBuffer>): Outcome<BytesWritten> = writeGathered(buffers, writePolicy.toDuration())

    /** Finishes the send side so the peer sees the end of it. Idempotent; a sink with nothing to announce does nothing. */
    suspend fun close() {}
}

/** A duplex byte stream: what protocols are written against and transports provide. */
interface ByteStream :
    ByteSource,
    ByteSink {
    /** Closes the whole stream. */
    override suspend fun close()
}

/**
 * A [ByteStream] that finishes its send side apart from its read side: the peer sees `End.PeerFinished`, reads still
 * work and writes fail. HTTP/3 request and response needs it.
 */
interface HalfCloseable : ByteStream {
    /** Finishes the send side. Idempotent; nothing once the stream is [close]d. */
    suspend fun finishWriting()
}

/**
 * A stream half that resets with an application code, which the peer sees as `End.PeerReset(code)`. Not a [ByteStream]:
 * it mixes onto whichever direction the stream has.
 */
interface Resettable {
    /** Aborts the stream with [errorCode]. Idempotent; reads and writes then fail as after a close. */
    suspend fun reset(errorCode: Long)
}

/**
 * A multiplexed connection over raw byte streams, no codec fixed: each accepted stream is classified by its own prefix
 * (HTTP/3 unidirectional stream types) before a decoder is attached.
 */
interface ByteStreamMux {
    /** Opens a bidirectional stream. */
    suspend fun openBidirectional(): ByteStream

    /** Opens a send-only stream; [ByteSink.close] finishes it. */
    suspend fun openUnidirectional(): ByteSink

    /** Accepts a peer-opened bidirectional stream, suspending until there is one. */
    suspend fun acceptBidirectional(): ByteStream

    /** Accepts a peer-opened receive-only stream, suspending until there is one. */
    suspend fun acceptUnidirectional(): ByteSource
}
