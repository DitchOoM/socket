package com.ditchoom.http.h3

import kotlinx.coroutines.CancellationException
import kotlin.time.Duration

/**
 * Abandons a peer-initiated [stream] whose read passed the caller's [deadline], and returns the named failure for
 * whoever was waiting on the stream. Shared by both roles: they face the same peer behaviour.
 *
 * The peer is told: RFC 9114 §4.1.1 makes `H3_REQUEST_CANCELLED` the code for a request either side gives up on
 * (§4.6 for a client abandoning a push stream), sent as RESET_STREAM + STOP_SENDING, so the peer's half does not stay
 * open until the connection ends. Quietly, because the connection may already be gone.
 */
internal suspend fun abandonStalledStream(
    stream: H3Stream,
    deadline: Duration,
    cause: Http3TransportException,
): Http3StreamException {
    val failure = Http3StreamException(Http3Violation.PeerStreamDeadlineExpired(stream.streamId.toHttp3StreamId(), deadline, cause))
    stream.resetQuietly(failure.errorCode, ResetWhy.PeerStalled(deadline))
    return failure
}

/** Resets this stream with [errorCode] for [why], ignoring a failure if the connection or stream is already gone. */
internal suspend fun H3Stream.resetQuietly(
    errorCode: Long,
    why: ResetWhy,
) {
    try {
        reset(errorCode, why)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        // Already torn down: nothing to reset.
    }
}

/**
 * Abandons [stream] as [abandonStalledStream] does when [failure] is its read passing [deadline]. Any other transport
 * failure is the stream's or the connection's own end, which the peer already knows: nothing is sent for it.
 */
internal suspend fun abandonIfStalled(
    stream: H3Stream,
    deadline: Duration,
    failure: Http3TransportException,
) {
    when (failure.failure) {
        is Http3TransportFailure.NotNow.ReadDeadlinePassed -> abandonStalledStream(stream, deadline, failure)
        is Http3TransportFailure.Gone.ConnectionEnded,
        is Http3TransportFailure.Gone.PeerStopped,
        is Http3TransportFailure.Gone.WriteDeadlinePassed,
        is Http3TransportFailure.Gone.WriteCut,
        Http3TransportFailure.NotNow.OpenDeadlinePassed,
        is Http3TransportFailure.Gone.ReadingStopped,
        is Http3TransportFailure.ReadRefused,
        is Http3TransportFailure.NotNow.SenderBusy,
        is Http3TransportFailure.NeverThis.TooLarge,
        -> Unit
    }
}
