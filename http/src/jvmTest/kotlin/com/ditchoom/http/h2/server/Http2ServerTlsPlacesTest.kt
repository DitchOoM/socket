@file:OptIn(
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
    com.ditchoom.io.InternalIoApi::class,
)

package com.ditchoom.http.h2.server

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.buffer.writeText
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Origin
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.ResponseHead
import com.ditchoom.http.Status
import com.ditchoom.http.Url
import com.ditchoom.http.client.Bodies
import com.ditchoom.http.client.ClientOverTlsTest
import com.ditchoom.http.client.HttpSettings
import com.ditchoom.http.client.get
import com.ditchoom.http.client.httpClient
import com.ditchoom.http.client.success
import com.ditchoom.http.server.servedBy
import com.ditchoom.io.Clocks
import com.ditchoom.io.write
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observer
import com.ditchoom.tcp.TlsConfig
import com.ditchoom.tcp.TlsServerConfig
import com.ditchoom.transport.HandshakesTurnedAway
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetAddress
import java.net.Socket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/**
 * `bindHttp2` over TLS keeps places for new clients as every TLS listener does: with clients that connect and say nothing in all of them, a
 * request is answered. No place becomes free by itself here, for the clock stands still.
 */
class Http2ServerTlsPlacesTest {
    @Test
    fun aRequestIsAnsweredWhileSilentClientsHoldEveryPlace() =
        runBlocking {
            val limits = Channel<Unit>(Channel.UNLIMITED)
            val full = CompletableDeferred<HandshakesTurnedAway>()
            val config =
                TransportConfig.Default
                    .withConnectTimeout(LIMIT)
                    .withClocks(Clocks(Held(limits), Clocks.System.wall))
                    .observe(AllLayers.Warning, Observer { if (it is HandshakesTurnedAway) full.complete(it).let { } })
            val silent = ArrayList<Socket>()
            try {
                withTimeout(2.minutes) {
                    connectionScope(config) {
                        val server =
                            bindHttp2(
                                BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral),
                                TlsServerConfig.of(ClientOverTlsTest.identity()),
                            ).servedBy {
                                respond(ResponseHead(Status.Ok, HttpVersion.Http2, Fields.Empty)) { write { writeText("over h2") }.let { } }
                            }.fold({ it }, { error("$it") })
                        // One more than there are places: the first has made room for the last, so every place is taken.
                        // Each has its place before the next dials: the listener's own queue is short.
                        repeat(PLACES + 1) {
                            silent += Socket(InetAddress.getByName("127.0.0.1"), server.port.number)
                            limits.receive()
                        }
                        assertEquals(1, full.await().count)
                        val http = httpClient(HttpSettings.Default.withTls(TlsConfig.Insecure))
                        val url = Url.Https(Origin.Https("127.0.0.1", server.port.number), RequestTarget("/x"))
                        assertEquals("over h2", http.get(url, Bodies.Text).success())
                    }
                }
            } finally {
                silent.forEach { it.close() }
            }
        }

    /** A clock that stands still, and tells [limits] of each handshake whose limit began. */
    private class Held(
        private val limits: Channel<Unit>,
    ) : Clock {
        override fun now(): Nanos = Nanos(1)

        override suspend fun sleepUntil(time: Nanos) {
            if (time.raw == now().raw + LIMIT.inWholeNanoseconds) limits.trySend(Unit).let { }
            awaitCancellation()
        }
    }

    private companion object {
        val LIMIT = 5.minutes

        /** The handshakes one listener has under way at most. */
        const val PLACES = 1024
    }
}
