@file:OptIn(ExperimentalAtomicApi::class, InternalQuicApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.http.h3

import com.ditchoom.http.HttpUnfinished
import com.ditchoom.http.h3.tunnel.UdpTunnels
import com.ditchoom.http.h3.webtransport.WebTransportRouting
import com.ditchoom.http.h3.webtransport.WebTransportUnfinished
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.QuicLayerAbove
import com.ditchoom.quic.QuicLeft
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Unfinished
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * HTTP/3 over one QUIC connection, as the connection's close sees it: before a graceful close, [goodbye] (the role's own:
 * a server's two GOAWAYs), every WebTransport session asked to wind down (`WT_DRAIN_SESSION`), and then every request and session
 * in flight; after it, what [flights] still holds, as [HttpUnfinished], and what [sessions] still holds, as [WebTransportUnfinished]. The
 * answer is the first one given: a second close of the connection answers the same account.
 */
internal class Http3Layer(
    val flights: RequestsInFlight,
    /** Whether the connection carries WebTransport sessions: when it does, they are told to wind down, waited for, and listed. */
    private val webTransport: WebTransportRouting,
    /** The connection's UDP tunnels, which have no end of their own to wait for: they are ended once the requests are. */
    private val tunnels: UdpTunnels,
    private val goodbye: suspend () -> Unit,
) : QuicLayerAbove {
    private val account = AtomicReference<Account>(Account.Unasked)

    private sealed interface Account {
        data object Unasked : Account

        class Told(
            val unfinished: List<Unfinished>,
        ) : Account
    }

    /** Says the goodbye, once, and returns once no request is in flight and every UDP tunnel was ended. Gives way to cancellation. */
    override suspend fun finish() {
        sayGoodbye()
        flights.awaitNone()
        tunnels.endAll()
        when (webTransport) {
            WebTransportRouting.Off -> Unit
            is WebTransportRouting.On -> webTransport.endpoint.sessions.awaitNoneLive()
        }
    }

    /** Says the goodbye alone, as a server does at `stopAccepting`: the requests and sessions in flight go on, the sessions asked to wind down. */
    suspend fun sayGoodbye() {
        // The sessions are asked first, as the upper layer; the ones a peer's CONNECT admitted while the goodbye took its round trip are asked after.
        when (webTransport) {
            WebTransportRouting.Off -> goodbye()
            is WebTransportRouting.On -> {
                webTransport.endpoint.sessions.askAll()
                goodbye()
                webTransport.endpoint.sessions.drainAll()
            }
        }
    }

    override fun owed(
        at: Where.Link,
        why: UnfinishedWhy,
        left: QuicLeft,
    ): List<Unfinished> {
        val seen = account.load()
        if (seen is Account.Told) return seen.unfinished
        val requests = flights.owed()
        val running =
            when (webTransport) {
                WebTransportRouting.Off -> emptyList()
                is WebTransportRouting.On -> webTransport.endpoint.sessions.owed(left)
            }
        val made =
            Account.Told(
                buildList {
                    if (requests.isNotEmpty()) add(HttpUnfinished(at, why, requests))
                    if (running.isNotEmpty()) add(WebTransportUnfinished(at, why, running, left.datagramsNotSent))
                },
            )
        if (account.compareAndSet(seen, made)) return made.unfinished
        return (account.load() as Account.Told).unfinished
    }
}
