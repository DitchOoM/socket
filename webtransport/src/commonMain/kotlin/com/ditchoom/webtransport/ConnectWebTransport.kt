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
// The browser dials with the platform's own `WebTransport`, which is its connection; everywhere else a session is one HTTP/3 connection's.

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
 * Opens a WebTransport session to [url] (an `https://` URL; the path is the WebTransport resource) and answers it, or why there is
 * none. The session belongs to this owner: its shutdown, graceful or not, ends it (a graceful end asks the peer to wind the session
 * down with `WT_DRAIN_SESSION` and waits for the app to end it, within its limit), and a session that ended by itself leaves the owner.
 * [config] and [onThrow] are this connect's; the connect is bounded by [TransportConfig.connectTimeout].
 *
 * On jvm, android and native this brings up an HTTP/3 connection to the URL's authority and issues the Extended CONNECT, the session
 * its connection's; in the browser it is the platform's `WebTransport`, whose pooling [WebTransportOptions.allowPooling] asks for.
 * More than one session on one connection is the HTTP/3 module's `connectHttp3` with `Http3Connection.connectWebTransport`.
 *
 * The [url] is a typed `https` URL, so there is no text to reject here: parse one with `Url.parse` or write `Url.Https("https://host/path")`.
 */
suspend fun ConnectionScope.connectWebTransport(
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<WebTransportSession> =
    dialWebTransport(url, options, config, onThrow).fold({ dialed -> Outcome.ok(dialed.session) }, { Outcome.failed(it) })

/**
 * [connectWebTransport] on this owner, then [block] with the session as its receiver. When [block] ends the session is closed
 * and so is the connection it was dialled on: gracefully after a return or a cancellation, as [onThrow] says after a throw (which
 * goes on to the caller). The failure is only the connect's; [block] did not run then.
 */
suspend fun <R> ConnectionScope.connectWebTransport(
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R> = dialWebTransport(url, options, config, onThrow).ran(onThrow, block)

/** [connectWebTransport] with an owner of its own for [block]: the session and its connection end when [block] does. The owner's [config] and [onThrow] are the connect's. */
suspend fun <R> connectWebTransport(
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R> = connectionScope(config, onThrow) { connectWebTransport(url, options, config, onThrow, block) }

/** A session as its dial made it, and what ends the connection it was dialled on (nothing the owner does not already end, in the browser). */
internal class DialedWebTransport(
    val session: WebTransportSession,
    val closeConnection: suspend (Shutdown) -> Unit,
)

/** Dials [url] on this owner: the platform's own way (an HTTP/3 connection on the owner, or the browser's `WebTransport`). */
internal expect suspend fun ConnectionScope.dialWebTransport(
    url: Url.Https,
    options: WebTransportOptions,
    config: TransportConfig,
    onThrow: OnThrow,
): Outcome<DialedWebTransport>

/** How a session's block ended. */
private enum class BlockEnding { Returned, Cancelled, Threw }

/** Runs [block] as the dialed session's block: when it ends the session closes, then its connection, as the block's end says. */
internal suspend fun <R> Outcome<DialedWebTransport>.ran(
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
