package com.ditchoom.socket.http3

import com.ditchoom.socket.http3.codec.Http3StreamId
import com.ditchoom.socket.quic.QuicAppErrorCode
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicStreamReadError
import kotlin.time.Duration

/**
 * A QUIC operation HTTP/3 made for the caller did not complete, as [failure] says: the connection ended, the peer
 * stopped a stream, or a deadline passed. An HTTP/3 protocol violation is an
 * [Http3StreamException][com.ditchoom.socket.http3.codec.Http3StreamException] instead.
 */
class Http3TransportException(
    val failure: Http3TransportFailure,
) : Exception(failure.toString())

/** Why a QUIC operation HTTP/3 made did not complete. */
sealed interface Http3TransportFailure {
    /** The QUIC connection ended, as [end] says, before the operation completed. */
    data class ConnectionEnded(
        val end: QuicConnectionEnd,
    ) : Http3TransportFailure {
        override fun toString(): String = "ConnectionEnded($end)"
    }

    /** The peer asked this side to stop sending on [streamId], with [code] (STOP_SENDING). */
    data class PeerStopped(
        val streamId: Http3StreamId,
        val code: QuicAppErrorCode,
    ) : Http3TransportFailure {
        override fun toString(): String = "PeerStopped(${streamId.id}, $code)"
    }

    /** No bytes arrived on [streamId] within [deadline]; the stream is still open. */
    data class ReadDeadlinePassed(
        val streamId: Http3StreamId,
        val deadline: Duration,
    ) : Http3TransportFailure {
        override fun toString(): String = "ReadDeadlinePassed(${streamId.id}, $deadline)"
    }

    /**
     * A write on [streamId] passed its deadline after the QUIC stack took [bytesTaken] bytes of it; the sending
     * direction was reset, so the peer never reads the part as the whole.
     */
    data class WriteDeadlinePassed(
        val streamId: Http3StreamId,
        val bytesTaken: Long,
    ) : Http3TransportFailure {
        override fun toString(): String = "WriteDeadlinePassed(${streamId.id}, $bytesTaken)"
    }

    /** A read on [streamId] after this side stopped reading it (STOP_SENDING) or reset it: nothing more is read. */
    data class ReadingStopped(
        val streamId: Http3StreamId,
    ) : Http3TransportFailure {
        override fun toString(): String = "ReadingStopped(${streamId.id})"
    }

    /** QUIC refused a read on [streamId] as [error] says: another read was out on the stream, say. */
    data class ReadRefused(
        val streamId: Http3StreamId,
        val error: QuicStreamReadError,
    ) : Http3TransportFailure {
        override fun toString(): String = "ReadRefused(${streamId.id}, $error)"
    }

    /** QUIC refused a write on [streamId]: another call was sending on it, and a stream has one sender at a time. */
    data class SenderBusy(
        val streamId: Http3StreamId,
    ) : Http3TransportFailure {
        override fun toString(): String = "SenderBusy(${streamId.id})"
    }

    /** QUIC refused a value on [streamId] that needs [neededBytes], more than the [maxBytes] a stream takes for one value. */
    data class TooLarge(
        val streamId: Http3StreamId,
        val neededBytes: Int,
        val maxBytes: Int,
    ) : Http3TransportFailure {
        override fun toString(): String = "TooLarge(${streamId.id}, $neededBytes, $maxBytes)"
    }

    /** The peer's stream limit stayed reached for as long as the connection's stream-open policy waits. */
    data object OpenDeadlinePassed : Http3TransportFailure
}
