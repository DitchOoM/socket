@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.http.Url
import com.ditchoom.io.IoDsl
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.DialCheck
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.time.Duration

/** The platform's own `WebTransport` connected to [url], as the neutral session; the leaf source set's. */
internal expect suspend fun openBrowserSession(
    url: String,
    options: WebTransportOptions,
): WebTransportSession

/**
 * The browser dial: the platform's `WebTransport`, which is its own connection, so the session is what the owner holds. A connect
 * that failed holds nothing. [config] bounds nothing here: the browser decides when its connect gives up. A config with a
 * [DialCheck] dials nothing, because the browser never says which address it is about to dial.
 */
private suspend fun ConnectionScope.dialBrowser(
    url: Url.Https,
    options: WebTransportOptions,
    config: TransportConfig,
): Outcome<DialedWebTransport> {
    if (config.dialCheck !== DialCheck.None) return Outcome.failed(WebTransportRejected(WebTransportFailure.DialCheckNotPossible))
    val session =
        try {
            openBrowserSession(url.toString(), options)
        } catch (failed: WebTransportException) {
            return Outcome.failed(WebTransportRejected(failed.failure))
        }
    val owned = OwnedBrowserSession(session, LinkNames.next("webtransport"), onThrow)
    val place =
        admit(owned) ?: run {
            session.close()
            return Outcome.failed(refuse(owned))
        }
    // A session that ended by itself leaves the owner.
    CoroutineScope(SupervisorJob()).launch {
        session.awaitEnd()
        leave(place)
    }
    return Outcome.ok(DialedWebTransport(session) { })
}

/**
 * Opens a WebTransport session to [url] (an `https://` URL; the path is the WebTransport resource) and answers it, or why there is
 * none. The session belongs to this owner: its shutdown, graceful or not, ends it (a graceful end asks the peer to wind the session
 * down with `WT_DRAIN_SESSION` and waits for the app to end it, within its limit), and a session that ended by itself leaves the owner.
 * [config] and [onThrow] are this connect's; the connect is bounded by [TransportConfig.connectTimeout].
 *
 * This is the browser's: the platform's `WebTransport`, whose pooling [WebTransportOptions.allowPooling] asks for. On jvm, android
 * and native the HTTP/3 module's `connectWebTransport(engine, url)` does the same on an HTTP/3 connection to the URL's authority.
 *
 * The [url] is a typed `https` URL, so there is no text to reject here: parse one with `Url.parse` or write `Url.Https("https://host/path")`.
 */
suspend fun ConnectionScope.connectWebTransport(
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    config: TransportConfig = this.config,
    onThrow: OnThrow = this.onThrow,
): Outcome<WebTransportSession> = dialBrowser(url, options, config).fold({ dialed -> Outcome.ok(dialed.session) }, { Outcome.failed(it) })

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
): Outcome<R> = dialBrowser(url, options, config).ran(onThrow, block)

/** [connectWebTransport] with an owner of its own for [block]: the session and its connection end when [block] does. The owner's [config] and [onThrow] are the connect's. */
suspend fun <R> connectWebTransport(
    url: Url.Https,
    options: WebTransportOptions = WebTransportOptions.Default,
    config: TransportConfig = TransportConfig.Default,
    onThrow: OnThrow = OnThrow.Cut,
    block: @IoDsl suspend WebTransportSession.() -> R,
): Outcome<R> = connectionScope(config, onThrow) { connectWebTransport(url, options, config, onThrow, block) }

/** A browser session as its owner holds it: ending it closes the `WebTransport`, which the browser answers with the peer's own end. */
private class OwnedBrowserSession(
    private val session: WebTransportSession,
    override val at: Where.Link,
    override val onThrow: OnThrow,
) : Owned {
    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): OwnedEnd {
        session.close()
        return OwnedEnd.Clean
    }

    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): OwnedEnd {
        session.close()
        return OwnedEnd.Clean
    }
}
