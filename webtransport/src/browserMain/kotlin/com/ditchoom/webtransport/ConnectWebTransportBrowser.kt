@file:OptIn(InternalSocketApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.http.Url
import com.ditchoom.outcome.Outcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.OwnedEnd
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.UnfinishedWhy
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
 * that failed holds nothing. [config] bounds nothing here: the browser decides when its connect gives up.
 */
internal actual suspend fun ConnectionScope.dialWebTransport(
    url: Url.Https,
    options: WebTransportOptions,
    config: TransportConfig,
    onThrow: OnThrow,
): Outcome<DialedWebTransport> {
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
