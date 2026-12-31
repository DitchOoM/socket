package com.ditchoom.http.h3

import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.outcome.DeadlinePassed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.RawCode
import com.ditchoom.outcome.TransferFailed
import com.ditchoom.outcome.Value
import com.ditchoom.quic.QuicAppErrorCode
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicStreamReadError
import kotlin.time.Duration

/**
 * A QUIC operation HTTP/3 made for the caller did not complete, as [failure] says: the connection ended, the peer
 * stopped a stream, or a deadline passed. An HTTP/3 protocol violation is an
 * [Http3StreamException][com.ditchoom.http.h3.Http3StreamException] instead.
 */
@ExperimentalHttpApi
public class Http3TransportException(
    public val failure: Http3TransportFailure,
) : Exception(failure.toString())

/**
 * This as the write it stopped answers it: the bound that passed, the peer's reset, our own, the connection's end. What is left is a bug of
 * this module's or a value QUIC does not take, which stays what was thrown.
 */
internal fun Http3TransportException.asFailure(): TransferFailed =
    when (val why = failure) {
        is Http3TransportFailure.Gone.ConnectionEnded -> why.end.asHttp3End()
        is Http3TransportFailure.Gone.PeerStopped -> End.PeerReset(H3Code.decode(why.code.value))
        is Http3TransportFailure.Gone.WriteDeadlinePassed -> DeadlinePassed(why.bytesTaken)
        is Http3TransportFailure.Gone.WriteCut -> End.WeReset(RawCode(Http3ErrorCode.REQUEST_CANCELLED))
        is Http3TransportFailure.Gone.ReadingStopped, is Http3TransportFailure.NotNow, is Http3TransportFailure.NeverThis,
        is Http3TransportFailure.ReadRefused,
        -> End.Threw(this)
    }

/**
 * Why a QUIC operation HTTP/3 made did not complete, grouped by what the caller does next, as the core's send answers
 * are: [Gone] (stop), [NotNow] (wait or retry), [NeverThis] (change the value); a [ReadRefused] says what QUIC refused.
 */
@ExperimentalHttpApi
public sealed interface Http3TransportFailure {
    /** Stop: nothing more goes this way. */
    public sealed interface Gone : Http3TransportFailure {
        /** The QUIC connection ended, as [end] says, before the operation completed. */
        @Value
        public class ConnectionEnded(
            public val end: QuicConnectionEnd,
        ) : Gone {
            override fun toString(): String = "ConnectionEnded($end)"
        }

        /** The peer asked this side to stop sending on [streamId], with [code] (STOP_SENDING). */
        @Value
        public class PeerStopped(
            public val streamId: Http3StreamId,
            public val code: QuicAppErrorCode,
        ) : Gone {
            override fun toString(): String = "PeerStopped(${streamId.id}, $code)"
        }

        /**
         * A write on [streamId] passed its deadline after the QUIC stack took [bytesTaken] bytes of it; the sending
         * direction was reset, so the peer never reads the part as the whole.
         */
        @Value
        public class WriteDeadlinePassed(
            public val streamId: Http3StreamId,
            public val bytesTaken: Long,
        ) : Gone {
            override fun toString(): String = "WriteDeadlinePassed(${streamId.id}, $bytesTaken)"
        }

        /** An earlier write on [streamId] was cancelled after a part of it went: the sending direction was reset, and nothing follows a part. */
        @Value
        public class WriteCut(
            public val streamId: Http3StreamId,
        ) : Gone {
            override fun toString(): String = "WriteCut(${streamId.id})"
        }

        /** A read on [streamId] after this side stopped reading it (STOP_SENDING) or reset it: nothing more is read. */
        @Value
        public class ReadingStopped(
            public val streamId: Http3StreamId,
        ) : Gone {
            override fun toString(): String = "ReadingStopped(${streamId.id})"
        }
    }

    /** Wait or retry: the stream or connection goes on. */
    public sealed interface NotNow : Http3TransportFailure {
        /** No bytes arrived on [streamId] within [deadline]; the stream is still open. */
        @Value
        public class ReadDeadlinePassed(
            public val streamId: Http3StreamId,
            public val deadline: Duration,
        ) : NotNow {
            override fun toString(): String = "ReadDeadlinePassed(${streamId.id}, $deadline)"
        }

        /** QUIC refused a write on [streamId]: another call was sending on it, and a stream has one sender at a time. */
        @Value
        public class SenderBusy(
            public val streamId: Http3StreamId,
        ) : NotNow {
            override fun toString(): String = "SenderBusy(${streamId.id})"
        }

        /** The peer's stream limit stayed reached for as long as the connection's stream-open policy waits. */
        public data object OpenDeadlinePassed : NotNow
    }

    /** Never this value as it is. */
    public sealed interface NeverThis : Http3TransportFailure {
        /** QUIC refused a value on [streamId] that needs [neededBytes], more than the [maxBytes] a stream takes for one value. */
        @Value
        public class TooLarge(
            public val streamId: Http3StreamId,
            public val neededBytes: ByteCount,
            public val maxBytes: ByteCount,
        ) : NeverThis {
            override fun toString(): String = "TooLarge(${streamId.id}, $neededBytes, $maxBytes)"
        }
    }

    /**
     * QUIC refused a read on [streamId] as [error] says: another read was out on the stream (wait), or the stream is in
     * no state to read (stop). Ungrouped, because [error] decides which.
     */
    @Value
    public class ReadRefused(
        public val streamId: Http3StreamId,
        public val error: QuicStreamReadError,
    ) : Http3TransportFailure {
        override fun toString(): String = "ReadRefused(${streamId.id}, $error)"
    }
}
