@file:OptIn(
    InternalQuicApi::class,
    ExperimentalSansIoApi::class,
    InternalIoApi::class,
    InternalSocketApi::class,
)

package com.ditchoom.http.h3

import com.ditchoom.http.h3.server.Http3ServerOptions
import com.ditchoom.buffer.ByteCount
import com.ditchoom.http.Status
import com.ditchoom.http.h3.server.LiveHttp3Connections
import com.ditchoom.http.h3.server.serveHttp3
import com.ditchoom.io.InternalIoApi
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.IncomingStreams
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.PeerVerification
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.quiche.core.edge.VirtualPair
import com.ditchoom.quic.quiche.core.edge.public
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A server connection whose role ends before its control stream is open has nobody to say goodbye to: a server that is
 * stopping while it ends must still return. The order is forced: the goodbye is asked while the open waits for the pair,
 * then the role is cut, and only then does the pair run.
 */
class Http3GoodbyeBeforeControlVirtualTest {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(Http3Alpn))
            .withPeerVerification(PeerVerification.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)
            // No peer stream credit: the server's control stream waits for it, so it is not open when the goodbye is asked.
            .withIncomingStreams(IncomingStreams.Refuse)

    @Test
    fun aGoodbyeAskedWhileTheControlStreamOpensReturnsWhenTheRoleEndsBeforeItIsOpen() =
        VirtualPair.with(options, oneWay = 5.milliseconds) { pair ->
            val accepted = async { pair.accept() }
            pair.runUntil(within = 60.seconds) { accepted.isCompleted }
            val server = accepted.await().public()
            val config = ManualClock().config()
            val live = LiveHttp3Connections()
            val serving =
                launch {
                    serveHttp3(
                        QuicLink(server, config),
                        config,
                        Http3ServerOptions.Default,
                        live = live,
                    ) { respond(h3Head(Status.NotFound)) }
                }
            yield()
            val goodbye = async { live.sayGoodbyeToAll() }
            yield()
            serving.cancel()
            pair.runUntil(within = 30.seconds) { goodbye.isCompleted }
            assertTrue(goodbye.isCompleted, "the goodbye returned: there was no control stream to say it on")
        }
}
