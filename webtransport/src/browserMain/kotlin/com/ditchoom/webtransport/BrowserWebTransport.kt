@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(InternalSocketApi::class, EngineApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.address.AroundVpn
import com.ditchoom.address.Dialed
import com.ditchoom.http.Url
import com.ditchoom.io.ExperimentalIoApi
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.Value
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.Dialing
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.NetworksHere
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.RouteAnswer
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.handedOver
import com.ditchoom.transport.routeAmong
import com.ditchoom.transport.shutdownReportOf
import kotlin.time.Duration

/** Whether a browser may put a session on an HTTP/3 connection it has already (the constructor's `allowPooling`). */
@ExperimentalIoApi
enum class BrowserPooling {
    /** A connection of its own, the browser's default. */
    Dedicated,

    /** The browser may share one. A session with pinned certificate hashes gets its own all the same: no browser pools those. */
    Shared,
}

/**
 * The page's own `WebTransport`, for [connectWebTransport]: the browser does HTTP/3 and decides by itself when its connect gives up, so
 * [TransportConfig.connectTimeout] bounds nothing here. It never says which address it is about to dial, so a config with a
 * [com.ditchoom.transport.DialCheck] dials nothing and answers [SessionNotOpened.BadSetup.DialCheckNotPossible], and one that may use only some networks answers that none can be chosen.
 */
@ExperimentalIoApi
@Value
class BrowserWebTransport(
    /** Whether the browser may share a connection between sessions. */
    val pooling: BrowserPooling = BrowserPooling.Dedicated,
) : WebTransportEngine {
    @InternalSocketApi
    override suspend fun dial(
        owner: ConnectionScope,
        url: Url.Https,
        options: WebTransportOptions,
        config: TransportConfig,
        onThrow: OnThrow,
    ): Outcome<DialedWebTransport, SessionNotOpened> {
        if (config.dialing is Dialing.Checked) return Outcome.failed(SessionNotOpened.BadSetup.DialCheckNotPossible)
        val around = config.aroundVpnOr(AroundVpn.Never)
        when (val route = config.networks.routeAmong(Dialed.Target(url.origin.dial), around) { NetworksHere.CannotChoose }) {
            is RouteAnswer.By -> Unit
            is RouteAnswer.Refused -> return Outcome.failed(SessionNotOpened.NoConnection(NotOpened(route.failure, route.failure.dialed)))
        }
        owner.refusal()?.let { return Outcome.failed(SessionNotOpened.NoConnection(it)) }
        val pooled = if (options.serverCertificateHashes.isEmpty()) pooling else BrowserPooling.Dedicated
        return openBrowserSession(url.toString(), options, pooled, config).fold(
            { session ->
                // A page can end a session with a close only.
                owner.holds(
                    session,
                    OwnedBrowserSession(session, LinkNames.next("webtransport"), onThrow),
                    finish = { val _ = session.finish(it) },
                    cut = { val _ = session.closeNow() },
                )
            },
            { Outcome.failed(it) },
        )
    }
}

/** The platform's own `WebTransport` connected to [url], as the neutral session, or a [SessionNotOpened]; the leaf source set's. */
internal expect suspend fun openBrowserSession(
    url: String,
    options: WebTransportOptions,
    pooling: BrowserPooling,
    config: TransportConfig,
): Outcome<BrowserWebTransportSession, SessionNotOpened>

/** A browser session as its owner holds it: ending it closes the `WebTransport`. A page has no way to ask for a drain first. */
internal class OwnedBrowserSession(
    private val session: BrowserWebTransportSession,
    override val at: Where.Link,
    override val onThrow: OnThrow,
) : Owned {
    // May it say Confirmed? Never: the browser's API shows no acknowledgement of what was written, so an end in order is HandedOver.

    /** Closes the session once the finishes under way are answered. One that the peer reset, or that the browser lost, before that is told ([WebTransportSessionCut]). */
    override suspend fun endGracefully(
        by: ScopeEnd,
        within: Duration,
    ): ShutdownReport =
        when (val closing = session.finish(within)) {
            BrowserWebTransportSession.Closing.Begun -> handedOver()
            is BrowserWebTransportSession.Closing.OverBefore -> leftBy(closing.end)
        }

    /** Closes the session. One that was still running was cut. */
    override suspend fun endImmediately(
        by: ScopeEnd,
        why: UnfinishedWhy,
    ): ShutdownReport =
        when (val closing = session.closeNow()) {
            BrowserWebTransportSession.Closing.Begun -> shutdownReportOf(WebTransportSessionCut(at, why))
            is BrowserWebTransportSession.Closing.OverBefore -> leftBy(closing.end)
        }

    private fun leftBy(end: End): ShutdownReport =
        if (end is End.Lost ||
            end is End.PeerReset
        ) {
            shutdownReportOf(WebTransportSessionCut(at, UnfinishedWhy.PeerGone(end)))
        } else {
            handedOver()
        }
}
