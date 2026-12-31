@file:OptIn(InternalSocketApi::class, InternalIoApi::class)

package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.h3.Http3Alpn
import com.ditchoom.http.h3.InThePairsSteps
import com.ditchoom.http.h3.client.forHttp3Client
import com.ditchoom.http.h3.client.forHttp3Server
import com.ditchoom.http.h3.client.overHttp3
import com.ditchoom.http.h3.h3Head
import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.quiche.core.edge.End
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.webtransport.WebTransportSessionCut
import com.ditchoom.webtransport.connectWebTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import com.ditchoom.outcome.End as SessionEnd
import com.ditchoom.webtransport.WebTransportSession as NeutralSession

/** A session whose connection is lost (nothing comes through any more, over real quiche on a virtual clock) is lost to both sides, and no close. */
class WebTransportLostVirtualTest {
    private val options =
        QuicClientOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(20.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            .withIncomingStreams(IncomingStreams.Accept())

    @Test
    fun aLostConnectionIsALossToBothSidesAlsoToACloseThatComesAfterIt() =
        VirtualPair.with(
            options.forHttp3Client(WebTransportTransport.On),
            oneWay = 5.milliseconds,
            serverOptions = { it.forHttp3Server(WebTransportTransport.On) },
        ) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val client = pair.client.connection.public()
            val serverSession = CompletableDeferred<NeutralSession>()
            val clientSession = CompletableDeferred<NeutralSession>()
            val serving =
                launch {
                    server.serveHttp3(
                        InThePairsSteps,
                        options = Http3ServerOptions.Default.withWebTransport(WebTransportUse.On()),
                        onWebTransport = { offer ->
                            offer.accept {
                                serverSession.complete(this)
                                awaitEnd()
                            }
                        },
                        onRequest = { respond(h3Head(Status.NotFound)) },
                    )
                }
            val clientRun =
                launch {
                    client.overHttp3(webTransport = WebTransportUse.On()) {
                        val owner = ConnectionScope(CoroutineScope(SupervisorJob()))
                        val session =
                            owner.connectWebTransport(webTransportEngine(), Url.Https("https://localhost/wt")).getOrElse { error("$it") }
                        clientSession.complete(session)
                        session.awaitEnd()
                    }
                }
            try {
                pair.runUntil(within = 30.seconds) { serverSession.isCompleted && clientSession.isCompleted }
                for (end in End.entries) pair.hold(end)
                val ends = listOf(serverSession.await(), clientSession.await()).map { it to async { it.awaitEnd() } }
                pair.runUntil(within = 60.seconds) { ends.all { it.second.isCompleted } }
                for ((session, end) in ends) {
                    assertEquals(LossKind.IdleTimeout, assertIs<SessionEnd.Lost>(end.await()).why)
                    val cut = assertIs<WebTransportSessionCut>(assertIs<ShutdownReport.Incomplete>(session.close()).unfinished.single())
                    assertIs<SessionEnd.Lost>(assertIs<UnfinishedWhy.PeerGone>(cut.why).end)
                }
            } finally {
                clientRun.cancel()
                serving.cancel()
                endBoth(pair, client, server)
            }
        }
}
