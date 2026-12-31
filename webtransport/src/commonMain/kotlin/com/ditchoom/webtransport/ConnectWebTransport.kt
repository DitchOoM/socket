@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalSocketApi::class, EngineApi::class, InternalIoApi::class, ExperimentalHttpApi::class)
@file:MustUseReturnValues

package com.ditchoom.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.Url
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.IoDsl
import com.ditchoom.io.WorkEnd
import com.ditchoom.io.ownWork
import com.ditchoom.io.toldItsEnd
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.sansio.EngineApi
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * What opens WebTransport sessions here: the app names one, as it names a `QuicEngine`, and [connectWebTransport] is the same call on every
 * platform. In a browser it is `BrowserWebTransport`, the page's own `WebTransport`; everywhere else it is `Http3WebTransport` of the `http3`
 * module, on a QUIC engine.
 */
@ExperimentalIoApi
@SubclassOptInRequired(InternalSocketApi::class)
interface WebTransportEngine {
    /** Opens a session to [url] on [owner]; what [connectWebTransport] calls. */
    @InternalSocketApi
    suspend fun dial(
        owner: ConnectionScope,
        url: Url.Https,
        options: WebTransportOptions,
        config: TransportConfig,
        onThrow: OnThrow,
    ): Outcome<DialedWebTransport, Failure>
}

/**
 * Why no session was made: [failure] says. The session is the owner's: a connect that failed holds nothing. A failure of the
 * connection itself (unreachable, an untrusted certificate, an owner that ended) is the connection's own `Failure`, not this.
 */
@ExperimentalIoApi
@OptIn(ProtocolAuthor::class)
class WebTransportRejected(
    val failure: WebTransportFailure,
) : Failure {
    override val kind: FailureKind get() = failure.kind

    override fun toString(): String = "Failure/WebTransportRejected(failure=$failure)"
}

/**
 * A session as its engine made it, with the two ends of its block. Both end the connection it was dialled on as well, where that is the
 * session's own. [finish] closes it in order: what was finished on its streams arrives first, as far as the engine can tell, within the
 * limit it is given, which session and connection share. [cut] ends it at once because its block threw what it is given: the peer is told of no
 * close where the engine can say so.
 */
@InternalSocketApi
class DialedWebTransport(
    val session: WebTransportSession,
    val finish: suspend (Duration) -> Unit,
    val cut: suspend (Throwable) -> Unit,
)

/**
 * Opens a WebTransport session to [url] (an `https` URL; its path is the WebTransport resource) with [engine] and answers it, or why there
 * is none. The session belongs to this owner: its shutdown ends it (a graceful one lets the session be wound down first, where the engine
 * can ask for that, within its limit), and a session that ended by itself leaves the owner. [config] and [onThrow] are this connect's;
 * [TransportConfig.connectTimeout] bounds the connect where the engine makes the connection itself.
 */
@ExperimentalIoApi
suspend fun ConnectionScope.connectWebTransport(
    engine: WebTransportEngine,
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<WebTransportSession, Failure> =
    engine.dial(this, url, options, config, onThrow).fold({ dialed -> Outcome.ok(dialed.session) }, { Outcome.failed(it) })

/**
 * [connectWebTransport] on this owner, then [block] with the session as its receiver. When [block] ends the session is closed
 * and so is the connection it was dialled on: gracefully after a return or a cancellation, as [onThrow] says after a throw (which
 * goes on to the caller). A graceful end lets every stream [block] finished arrive before it tells the peer of the close, within
 * [Shutdown.DEFAULT_WITHIN] in all: what the peer has not acknowledged by then is cut, and the connection's report, which its observer is told,
 * lists it. A stream [block] left open ends with the session. The failure is only the connect's; [block] did not run then.
 */
@ExperimentalIoApi
suspend fun <R> ConnectionScope.connectWebTransport(
    engine: WebTransportEngine,
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R, Failure> = engine.dial(this, url, options, config, onThrow).ran(onThrow, block)

/** [connectWebTransport] with an owner of its own for [block]: the session and its connection end when [block] does. The owner's [config] and [onThrow] are the connect's. */
@ExperimentalIoApi
suspend fun <R> connectWebTransport(
    engine: WebTransportEngine,
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R, Failure> = connectionScope(config, onThrow) { connectWebTransport(engine, url, options, config, onThrow, block) }

/**
 * Runs [block] as the dialed session's block: when it ends the session finishes. A block that threw closed nothing: the
 * session is cut, as [onThrow] says, so the peer does not take what is missing for a clean end.
 */
private suspend fun <R> Outcome<DialedWebTransport, Failure>.ran(
    onThrow: OnThrow,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R, Failure> =
    fold(
        { dialed -> Outcome.ok(toldItsEnd({ dialed.over(it, onThrow) }) { dialed.session.block() }) },
        { Outcome.failed(it) },
    )

private suspend fun DialedWebTransport.over(
    how: WorkEnd,
    onThrow: OnThrow,
) {
    if (how is WorkEnd.Threw && onThrow == OnThrow.Cut) cut(how.thrown) else finish(Shutdown.DEFAULT_WITHIN)
}

/**
 * [session] on this owner as [owned], for an engine whose session is not one connection's of its own: it leaves the owner when it ends by
 * itself, and an owner that is ending takes none and ends it. [finish] and [cut] are [DialedWebTransport]'s.
 */
@InternalSocketApi
suspend fun ConnectionScope.holds(
    session: WebTransportSession,
    owned: Owned,
    finish: suspend (Duration) -> Unit,
    cut: suspend (Throwable) -> Unit,
): Outcome<DialedWebTransport, Failure> {
    val place = admit(owned) ?: return Outcome.failed(refuse(owned))
    CoroutineScope(SupervisorJob() + ownWork).launch {
        val _ = session.awaitEnd()
        leave(place)
    }
    return Outcome.ok(DialedWebTransport(session, finish, cut))
}
