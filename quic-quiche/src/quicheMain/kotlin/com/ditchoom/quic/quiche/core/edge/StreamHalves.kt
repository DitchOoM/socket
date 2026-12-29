@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.DEFAULT_MAX_FRAME_BYTES
import com.ditchoom.io.Deadline
import com.ditchoom.io.loop.CallerSide
import com.ditchoom.io.loop.Published
import com.ditchoom.quic.AbortWhy
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.StreamPriority
import com.ditchoom.quic.quiche.core.conn.Arrival
import kotlinx.coroutines.Runnable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** Where sending on a stream stands for its scheduling and its reset: open, or reset, once. */
private enum class Sending { Open, Reset }

/** Where a caller's receiving on a stream stands. */
private enum class Receiving {
    Open,

    /** A link has it: no call of its callers ends it. */
    Linked,
    Closed,
}

/** What [ReceiveHalf.stop] did: told the peer to stop now, or found the half closed already. */
internal enum class Stopping { Now, Already }

/**
 * The sending half of a stream of a [CoreConnection]: what a send-only stream is, and half of a bidirectional one. Its bytes and
 * its FIN go through the stream's [SendOutbox]; this one resets it and says how it is scheduled.
 */
@CallerSide
internal class SendHalf(
    internal val connection: CoreConnection,
    val id: QuicStreamId,
) {
    /** The connection's write policy. */
    val writePolicy: Deadline get() = connection.writePolicy

    private val use = AtomicReference(Sending.Open)

    /**
     * Resets this half with [code] once the [queued] bytes its callers queued are acknowledged (or after the write bound):
     * what a cancelled block does to a stream it did not finish. A half already reset is left alone.
     */
    fun resetAfterAcked(
        code: QuicAppErrorCode,
        queued: Long,
        release: Runnable,
    ) {
        if (use.compareAndSet(Sending.Open, Sending.Reset)) connection.resetSendingAfterAcked(id, code, queued, release)
    }

    /**
     * Sets how this half's bytes are scheduled. A finished half may still hold bytes quiche has not sent, so it is scheduled
     * as before; a reset half sends nothing more.
     */
    fun reprioritize(priority: StreamPriority) {
        when (use.load()) {
            Sending.Reset -> Unit
            Sending.Open -> connection.prioritizeSending(id, priority)
        }
    }

    /** Resets this half with [code] (RESET_STREAM) because of [why], finished or not; once only. */
    fun reset(
        code: QuicAppErrorCode,
        why: AbortWhy,
    ) {
        if (use.exchange(Sending.Reset) != Sending.Reset) connection.resetSending(id, code, why)
    }
}

/**
 * The receiving half of a stream of a [CoreConnection]: what a stream the peer opened to send only is, and half of a
 * bidirectional one. It reads, lets go of what is left, or tells the peer to stop; it cannot write.
 */
@Published
internal class ReceiveHalf(
    internal val connection: CoreConnection,
    val id: QuicStreamId,
    val readPolicy: Deadline,
    maxFrameBytes: ByteCount = DEFAULT_MAX_FRAME_BYTES,
) {
    // Held as an Int: a Long field would grow the object a stream allocates by 8 bytes, and no frame is larger than an Int.
    private val frameBytes = maxFrameBytes.toIntClamped()

    /** The most unread bytes the stream keeps, and the largest message its `receive` takes by default. */
    val maxFrameBytes: ByteCount get() = frameBytes.bytes

    private val use = AtomicReference(Receiving.Open)

    fun isOpen(): Boolean = use.load() == Receiving.Open

    /** Reads no more: what still arrives is dropped, and the peer is not told to stop. */
    fun close() {
        if (use.compareAndSet(Receiving.Open, Receiving.Closed)) connection.abandon(id)
    }

    /** Whether a link has this half from here, which it has not when it was closed. */
    fun linked(): Boolean = use.compareAndSet(Receiving.Open, Receiving.Linked)

    /** The link that had this half never ran: it is its callers' again. */
    fun unlinked() {
        use.compareAndSet(Receiving.Linked, Receiving.Open).let { }
    }

    /** Reads no more and tells the peer to stop sending with [code] (STOP_SENDING), unless this half was closed already or is a link's. */
    fun stop(code: QuicAppErrorCode): Stopping {
        if (!use.compareAndSet(Receiving.Open, Receiving.Closed)) return Stopping.Already
        connection.stopReading(id, code)
        return Stopping.Now
    }
}

/** A bidirectional stream: a [send] half and a [receive] half of the same id. */
internal class BidiStream(
    val send: SendHalf,
    val receive: ReceiveHalf,
) {
    val id: QuicStreamId get() = send.id
}

/** A stream the peer opened, as this side may use it, and whether it arrived before the handshake completed. */
internal sealed interface IncomingStream {
    class Bidirectional(
        val stream: BidiStream,
        val arrival: Arrival,
    ) : IncomingStream

    /** The peer opened it to send only: this side only reads it. */
    class ReceiveOnly(
        val receive: ReceiveHalf,
        val arrival: Arrival,
    ) : IncomingStream
}

/** The stream's id, whichever its shape. */
internal val IncomingStream.id: QuicStreamId
    get() =
        when (this) {
            is IncomingStream.Bidirectional -> stream.id
            is IncomingStream.ReceiveOnly -> receive.id
        }
