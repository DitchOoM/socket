@file:OptIn(InternalSocketApi::class)

package com.ditchoom.webtransport

import com.ditchoom.http.Url
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Rejected
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

// WebTransport opens on an owner (`ConnectionScope`), as TCP, QUIC and HTTP/3 do: `connectWebTransport`, in three forms. The plain
// form answers the session, which ends with the owner (or when its app closes it); the block form on the owner runs a block on it and
// ends the session, and the connection it was dialled on, with the block; the block form with no owner makes one for the block.
// The browser dials with the platform's own `WebTransport`, which is its connection (`browserMain`); everywhere else the HTTP/3
// module dials (its `connectWebTransport(engine, url)`), because the session is one HTTP/3 connection's and this module does not
// depend on it. Both end in [DialedWebTransport] and [ran].

/**
 * Why no session was made: [failure] says. The session is the owner's: a connect that failed holds nothing. A failure of the
 * connection itself (unreachable, an untrusted certificate, an owner that ended) is the connection's own `Failure`, not this.
 */
class WebTransportRejected(
    val failure: WebTransportFailure,
) : Rejected {
    override fun toString(): String = "Failure/Rejected/WebTransportRejected(failure=$failure)"
}

/**
 * A session as its dial made it, and what ends the connection it was dialled on (nothing the owner does not already end, in the browser).
 * What an engine's `connectWebTransport` hands to [ran].
 */
@InternalSocketApi
class DialedWebTransport(
    val session: WebTransportSession,
    val closeConnection: suspend (Shutdown) -> Unit,
)

/** How a session's block ended. */
private enum class BlockEnding { Returned, Cancelled, Threw }

/** Runs [block] as the dialed session's block: when it ends the session closes, then its connection, as the block's end says. */
@InternalSocketApi
suspend fun <R> Outcome<DialedWebTransport>.ran(
    onThrow: OnThrow,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R> =
    fold(
        { dialed ->
            var ending = BlockEnding.Cancelled
            try {
                Outcome.ok(dialed.session.block().also { ending = BlockEnding.Returned })
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                ending = BlockEnding.Threw
                throw t
            } finally {
                withContext(NonCancellable) {
                    dialed.session.close()
                    dialed.closeConnection(
                        when (ending) {
                            BlockEnding.Returned, BlockEnding.Cancelled -> Shutdown.Graceful()
                            BlockEnding.Threw -> if (onThrow == OnThrow.Cut) Shutdown.Immediate else Shutdown.Graceful()
                        },
                    )
                }
            }
        },
        { Outcome.failed(it) },
    )
