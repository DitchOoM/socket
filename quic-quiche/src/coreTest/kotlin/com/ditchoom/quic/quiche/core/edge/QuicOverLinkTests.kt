@file:OptIn(ExperimentalDatagramApi::class, EngineApi::class, InternalSocketApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.datagram.DatagramLink
import com.ditchoom.io.datagram.LinkClosed
import com.ditchoom.io.datagram.LinkWaits
import com.ditchoom.io.datagram.PayloadLimit
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.ReceiveRecords
import com.ditchoom.io.datagram.ReceiveResult
import com.ditchoom.io.datagram.SendRecords
import com.ditchoom.io.datagram.SendResult
import com.ditchoom.io.testkit.datagram.MemoryDatagramLink
import com.ditchoom.io.testkit.datagram.MemoryLinkLife
import com.ditchoom.outcome.orReturn
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.bindQuic
import com.ditchoom.quic.quiche.connectQuic
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.toPeerKey
import com.ditchoom.sansio.EngineApi
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * QUIC over a link the caller made ([MemoryDatagramLink], two ends of one in-memory queue): the handshake, a connection the server handles and the
 * close go through with no socket at all, and the claims and refusals that the lent channel has, a link has.
 */
class QuicOverLinkTests {
    private val options = coreTestOptions
    private val clientAt = SocketAddress(IpAddress("192.0.2.1"), Port(4433))
    private val serverAt = SocketAddress(IpAddress("192.0.2.2"), Port(4433))

    private fun ends() =
        MemoryDatagramLink.pair(
            room = 256,
            maxPayload = 1350,
            hearsFromSecond = serverAt.toPeerKey(),
            hearsFromFirst = clientAt.toPeerKey(),
        )

    @Test
    fun aConnectionOverALinkIsMadeHandledAndClosed() =
        recordedBlocking {
            withTimeout(30.seconds) {
                val (toServer, atServer) = ends()
                connectionScope {
                    val listener =
                        bindQuic(Quiche, atServer, serverAt, ALPN, platformTlsConfig(), options.forServer())
                            .orReturn { fail("not bound: $it") }
                    val handled = CompletableDeferred<Unit>()
                    val serving =
                        launch {
                            listener.serve {
                                handled.complete(Unit)
                                awaitEnd().let { }
                            }
                        }
                    try {
                        val connection =
                            connectQuic(Quiche, toServer, clientAt, serverAt, Host("localhost"), ALPN, options)
                                .orReturn { fail("no connection: $it") }
                        handled.await()
                        connection.close().let { }
                    } finally {
                        listener.closeAll()
                        serving.join()
                    }
                }
                assertSame(MemoryLinkLife.Open, toServer.life, "the connection closed the caller's link, which the caller keeps")
                assertSame(MemoryLinkLife.Open, atServer.life, "the listener closed the caller's link, which the caller keeps")
            }
        }

    @Test
    fun aLinkThatOneListenerHoldsIsNotGivenToAnother() =
        recordedBlocking {
            withTimeout(30.seconds) {
                val (_, atServer) = ends()
                connectionScope {
                    val listener =
                        bindQuic(Quiche, atServer, serverAt, ALPN, platformTlsConfig(), options.forServer())
                            .orReturn { fail("not bound: $it") }
                    try {
                        val second = bindQuic(Quiche, atServer, serverAt, ALPN, platformTlsConfig(), options.forServer())
                        val said = second.fold({ fail("a second listener was bound on a link one holds") }, { it.toString() })
                        assertTrue("Channel" in said, "a link one listener holds was refused as: $said")
                    } finally {
                        listener.closeAll()
                    }
                }
            }
        }

    @Test
    fun aLinkThatWaitsOnItsOwnIsRefusedTyped() =
        recordedBlocking {
            connectionScope {
                val result = bindQuic(Quiche, WaitsByItself, serverAt, ALPN, platformTlsConfig(), options.forServer())
                val said = result.fold({ fail("a link the loop cannot serve was bound") }, { it.toString() })
                assertTrue("LinkWaitNotServed" in said, "a link the loop cannot serve was refused as: $said")
            }
        }

    /** A link whose waits are the loop's to call for, which it cannot serve. */
    private object WaitsByItself : DatagramLink {
        override val waits: LinkWaits = LinkWaits.Completions

        override fun maxPayload(peer: PeerKey): PayloadLimit = PayloadLimit.of(1350)

        override fun send(records: SendRecords): SendResult = error("nothing is sent over a link that was refused")

        override fun receive(into: ReceiveRecords): ReceiveResult = error("nothing is received over a link that was refused")

        override fun close(): LinkClosed = LinkClosed.Closed
    }

    private companion object {
        val ALPN = Alpn("test")
    }
}
