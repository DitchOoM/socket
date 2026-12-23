package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.io.ByteSink
import com.ditchoom.io.Deadline
import com.ditchoom.io.WriteResult
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicSendSeam
import com.ditchoom.quic.SendEnd
import com.ditchoom.quic.StreamWrite
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/*
 * A write borrows the buffer it is given: the sender copies what it keeps, and the caller gives the run back. A test that
 * writes a buffer taken from the I/O pool and does not free it leaves the run out for the life of the process, and the
 * runs' slabs are direct memory (capped on JDK 21). These writes give the buffer back whatever the write answers, so a
 * test says what it sends in one expression.
 */

/** [QuicSendSeam.write] of [bytes], which are then freed. */
@OptIn(InternalQuicApi::class)
internal suspend fun QuicSendSeam.writeAndFree(
    bytes: ReadBuffer,
    end: SendEnd = SendEnd.More,
    policy: Deadline = writePolicy,
): StreamWrite =
    try {
        write(bytes, end, policy)
    } finally {
        bytes.freeIfNeeded()
    }

/** [ByteSink.writeAvailable] of [buffer], which is then freed. */
internal suspend fun ByteSink.writeAvailableAndFree(
    buffer: ReadBuffer,
    deadline: Duration,
): WriteResult =
    try {
        writeAvailable(buffer, deadline)
    } finally {
        buffer.freeIfNeeded()
    }

/** [OwnedWrites.write] of [buffer], which is then freed. */
internal suspend fun OwnedWrites.writeAndFree(
    buffer: ReadBuffer,
    deadline: Duration,
): WriteResult =
    try {
        write(buffer, deadline)
    } finally {
        buffer.freeIfNeeded()
    }

/**
 * The application's close of a connection it accepted, when its serving is over: what the connection still holds (stream bytes
 * nobody read, a pooled run) goes back when the application closes it, and a fixture that stops serving is the application.
 * Safe on a connection already closed, or one whose server has stopped.
 */
internal suspend fun CoreConnection.closeWhenServed() {
    withContext(NonCancellable) { runCatching { withTimeout(CLOSE_BOUND) { close(QuicError.NoError) } } }
}

private val CLOSE_BOUND = 5.seconds
