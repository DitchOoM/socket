package com.ditchoom.transport

import com.ditchoom.buffer.Charset
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.text.readString
import com.ditchoom.buffer.text.toReadBuffer
import com.ditchoom.io.ByteSink
import com.ditchoom.io.ByteSource
import com.ditchoom.io.BytesWritten
import com.ditchoom.io.lines
import com.ditchoom.io.read
import com.ditchoom.io.writeFully
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration

/*
 * Convenience helpers over the byte trichotomy (ByteSource / ByteSink).
 *
 * They are plain extensions — not part of the type — and they bridge the Outcome of a read back to the exception-throwing shape (SocketClosedException on clean EOF / reset) that string- and flow-oriented callers expect.
 *
 * Each overload defaults its deadline to the receiver's injected policy (readPolicy / writePolicy),
 * so a persistent stream's Deadline.UntilClosed is honored automatically.
 */

/**
 * Reads the next chunk as a [ReadBuffer], throwing [SocketClosedException] on clean EOF or reset.
 * Preserves the pre-v6 `read(): ReadBuffer` semantics for callers that prefer exceptions to
 * [Outcome] branching.
 */
@Throws(CancellationException::class, SocketClosedException::class)
suspend fun ByteSource.readBuffer(deadline: Duration = readPolicy.toDuration()): ReadBuffer =
    read(deadline).fold({ it }, { throw it.asReadException(deadline) })

/** Reads a single chunk and decodes it as a string. Throws [SocketClosedException] on EOF/reset. */
@Throws(CancellationException::class, SocketClosedException::class)
suspend fun ByteSource.readString(
    charset: Charset = Charset.UTF8,
    deadline: Duration = readPolicy.toDuration(),
): String {
    val buffer = readBuffer(deadline)
    return try {
        buffer.readString(buffer.remaining(), charset)
    } finally {
        buffer.freeIfNeeded()
    }
}

/**
 * Reads into [buffer], returning the number of bytes read. Default implementation reads a new
 * buffer and copies. Throws [SocketClosedException] on EOF/reset.
 */
@Throws(CancellationException::class, SocketClosedException::class)
suspend fun ByteSource.readInto(
    buffer: WriteBuffer,
    deadline: Duration = readPolicy.toDuration(),
): Int {
    val readBuffer = readBuffer(deadline)
    return try {
        val bytesRead = readBuffer.remaining()
        buffer.write(readBuffer)
        bytesRead
    } finally {
        readBuffer.freeIfNeeded()
    }
}

/**
 * Emits chunks until clean EOF or reset (both terminate the flow quietly), or until this side closes
 * the source: a close between reads or during one ends the flow quietly too. A connection that ends
 * any other way fails the flow with the transport's typed close (on QUIC, a `QuicCloseException`).
 */
fun ByteSource.readFlow(deadline: Duration = readPolicy.toDuration()): Flow<ReadBuffer> =
    flow {
        while (isOpen) {
            val result =
                try {
                    read(deadline)
                } catch (e: SocketClosedException.General) {
                    // A read cut short by this side's close: the collector's owner closed it.
                    if (!isOpen) return@flow
                    throw e
                }
            result.fold({ emit(it) }, {
                if (it is End.PeerFinished || it is End.PeerReset) return@flow
                throw it.asReadException(deadline)
            })
        }
    }

/** Emits decoded strings until EOF/reset. */
fun ByteSource.readFlowString(
    charset: Charset = Charset.UTF8,
    deadline: Duration = readPolicy.toDuration(),
): Flow<String> =
    readFlow(deadline).map {
        try {
            it.readString(it.remaining(), charset)
        } finally {
            it.freeIfNeeded()
        }
    }

/** Emits decoded lines until EOF/reset. */
fun ByteSource.readFlowLines(
    charset: Charset = Charset.UTF8,
    deadline: Duration = readPolicy.toDuration(),
): Flow<String> = readFlowString(charset, deadline).lines()

/** Encodes [string] and writes it. */
@Throws(CancellationException::class, SocketClosedException::class)
suspend fun ByteSink.writeString(
    string: String,
    charset: Charset = Charset.UTF8,
    deadline: Duration = writePolicy.toDuration(),
): BytesWritten = writeFully(string.toReadBuffer(charset), deadline).fold({ it }, { throw it.asWriteException(deadline) })

/** Frees the buffer of a read that got bytes; nothing to free for an end or a deadline. */
fun Outcome<ReadBuffer>.freeIfData() {
    fold({ it.freeIfNeeded() }, {})
}
