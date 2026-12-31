package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.client.Http3Connection
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Outcome
import com.ditchoom.transport.Shutdown

/**
 * Runs [block] on a session of this connection that [request] asks for, and closes the session when the block ends, as the block form of
 * [com.ditchoom.webtransport.connectWebTransport] does: for tests that send a request of their own, or see through to the session's core.
 */
internal suspend fun <R> Http3Connection.withSession(
    request: WebTransportRequest,
    block: suspend Http3WebTransportSession.() -> R,
): Outcome<R, Failure> =
    connectWebTransport(request).fold(
        { session ->
            try {
                Outcome.ok(session.block())
            } finally {
                session.core.finish(Shutdown.DEFAULT_WITHIN)
            }
        },
        { Outcome.failed(it) },
    )
