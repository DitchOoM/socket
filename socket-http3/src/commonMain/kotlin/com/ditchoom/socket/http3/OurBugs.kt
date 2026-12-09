package com.ditchoom.socket.http3

import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.socket.quic.QuicCloseException
import com.ditchoom.socket.quic.QuicStreamClosedException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Whether [e], from a write, a reset or a close HTTP/3 made as a best effort, says only that the stream or the connection
 * is already gone: the connection ended ([QuicCloseException]), this side had already ended the direction
 * ([QuicStreamClosedException]), or the transport answered [Http3TransportFailure.Gone]. Anything else is a bug and is
 * not swallowed.
 */
internal fun alreadyGone(e: Throwable): Boolean =
    e is QuicCloseException ||
        e is QuicStreamClosedException ||
        (e is Http3TransportException && e.failure is Http3TransportFailure.Gone)

/**
 * Our own code threw [bug] on a stream the connection cannot go on without: the peer did nothing wrong, so no violation
 * is recorded. The connection closes at once with `H3_INTERNAL_ERROR`, and [scope] (the connection's own) fails with
 * [bug], so whoever runs the connection has it thrown; it is rethrown here as well.
 */
internal suspend fun QuicLink.endOnOurBug(
    scope: CoroutineScope,
    bug: Throwable,
): Nothing {
    withContext(NonCancellable) { closeWithError(Http3ErrorCode.INTERNAL_ERROR) }
    scope.launch { throw bug }
    throw bug
}
