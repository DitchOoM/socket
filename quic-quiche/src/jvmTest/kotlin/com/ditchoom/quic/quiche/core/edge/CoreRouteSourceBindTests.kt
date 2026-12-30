package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.Deadline
import com.ditchoom.io.datagram.ERRNO_NOT_SURFACED
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.UnresolvedRouteSourceException
import com.ditchoom.quic.quiche.core.conn.AccessGuard
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.loop.LoopIo
import com.ditchoom.quic.quiche.core.ready.jdkStackOfThisRuntime
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.SocketView
import com.ditchoom.quic.quiche.core.testing.nativeStack
import com.ditchoom.quic.quiche.core.udp.EndpointLinks
import com.ditchoom.quic.quiche.core.udp.SocketBuffers
import com.ditchoom.quic.quiche.core.udp.SocketPeer
import com.ditchoom.quic.quiche.core.udp.toPeerKey
import com.ditchoom.quic.quiche.link.jdkLinks
import com.ditchoom.quic.quiche.link.nativeLinks
import com.ditchoom.quic.quiche.loadQuicheApi
import com.ditchoom.quic.tuning.UdpBatching
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.udp.UdpConnectError
import com.ditchoom.udp.UdpConnectException
import java.net.InetSocketAddress
import java.net.NoRouteToHostException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A core client's socket binds the address the route to its peer leaves from, never the unnamed wildcard: an unnamed
 * bind on macOS can draw a port whose 4-tuple to that peer another socket already holds, and fails the connect with
 * EADDRINUSE. A route the platform cannot resolve fails the connect typed, with nothing opened; a platform that names
 * the endpoint itself is let do so.
 */
class CoreRouteSourceBindTests {
    /** Counts the sockets a connect opened: each opened socket's io passes through it once. */
    private class Opened {
        var count = 0
        var last: EndpointLinks = FakeIo()

        fun wrap(io: EndpointLinks): EndpointLinks =
            io.also {
                count++
                last = it
            }
    }

    private suspend fun connect(
        port: Int,
        opened: Opened,
        routeSource: suspend () -> RouteSource,
    ): CoreClient =
        onIo {
            coreConnect(
                mismatch = MismatchResponse.Fail,
                host = Host(LOOPBACK),
                port = port,
                identity = Host("localhost"),
                options = coreTestOptions,
                // The tests count what the connect asks, not what this machine's network says meanwhile.
                network = { NetworkMonitor.AlwaysAvailable },
                factory = BufferFactory.Default,
                api = loadQuicheApi(),
                deadline = ConnectDeadline.after(WAIT, realClock.clocks),
                readPolicy = Deadline.Within(WAIT),
                writePolicy = Deadline.Within(WAIT),
                wrapIo = opened::wrap,
                routeSource = { routeSource() },
                flight = TEST_FLIGHT,
                access = AccessGuard.Unguarded,
                loops = realClock.loops,
            )
        }

    private fun quiche(test: suspend () -> Unit) = recordedBlocking { skipOnMissingNativeLib(CoreRouteSourceBindTests::class) { test() } }

    @Test
    fun theClientsSocketBindsTheRouteSourceAddressAndEchoes() =
        quiche {
            withCoreEchoServer(realClock) { server ->
                val opened = Opened()
                var asked = 0
                val client = connect(server.port, opened) { RouteSource.Resolved(LOOPBACK).also { asked++ } }
                assertEquals(1, asked, "the route was asked once")
                assertEquals(1, opened.count)
                val bound = assertIs<PeerKey>(SocketView.of(opened.last).local())
                assertEquals(InetSocketAddress(LOOPBACK, bound.port).toPeerKey(), bound, "the socket is bound to the route's source")
                val payload = Random(1).nextBytes(ECHO_BYTES)
                assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                client.connection.close(QuicError.NoError)
            }
        }

    /** Every way a route probe can fail ends the connect typed, naming the failure, before any socket is opened. */
    @Test
    fun aRouteThePlatformCannotResolveFailsTheConnectWithNoSocketOpened() =
        quiche {
            val refusal = UdpConnectException(UdpConnectError.Unreachable(ERRNO_NOT_SURFACED), NoRouteToHostException("No route to host"))
            val failures: List<RouteProbeFailure> =
                listOf(
                    RouteProbeFailure.ProbeRefused(refusal),
                    RouteProbeFailure.SourceAddressUnknown,
                    RouteProbeFailure.SourceAddressUnnamed("0.0.0.0"),
                )
            for (failure in failures) {
                val opened = Opened()
                val thrown =
                    try {
                        connect(UNUSED_PORT, opened) { RouteSource.Unresolved(failure) }
                        throw AssertionError("$failure: the connect went ahead on an unresolved route")
                    } catch (unresolved: UnresolvedRouteSourceException) {
                        unresolved
                    }
                assertSame(failure, thrown.reason, "the failure the connect names")
                assertEquals(0, opened.count, "$failure: a socket was opened on a route nobody resolved")
            }
        }

    /** A platform that names the endpoint itself is asked nothing: the socket binds the wildcard and the connect echoes. */
    @Test
    fun aPlatformThatAssignsTheEndpointBindsTheWildcardAndConnects() =
        quiche {
            withCoreEchoServer(realClock) { server ->
                val opened = Opened()
                val client = connect(server.port, opened) { RouteSource.PlatformAssigned }
                assertEquals(1, opened.count)
                val payload = Random(2).nextBytes(ECHO_BYTES)
                assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                client.connection.close(QuicError.NoError)
            }
        }

    /**
     * The bind on real sockets: with [HELD] sockets already bound to the route's source and connected to one peer, as
     * a process holding many connections to one server has, [DRAWS] more opened the way a connect opens its socket all
     * succeed. An unnamed bind lost about 29 of 2000 such draws on macOS to EADDRINUSE.
     */
    @Test
    fun aSocketBoundToTheRouteSourceNeverLosesADrawToTheSocketsAlreadyHeldToThePeerOnTheJdkStack() =
        neverLosesADraw(LoopIo { jdkLinks(jdkStackOfThisRuntime()) })

    @Test
    fun aSocketBoundToTheRouteSourceNeverLosesADrawToTheSocketsAlreadyHeldToThePeerOnTheNativeStack() {
        val stack = nativeStack(CoreRouteSourceBindTests::class)
        neverLosesADraw(LoopIo { nativeLinks(stack) })
    }

    private fun neverLosesADraw(io: LoopIo) =
        recordedBlocking {
            val bind = InetSocketAddress(LOOPBACK, 0).toPeerKey()
            val peer = SocketPeer.Connected(InetSocketAddress(LOOPBACK, UNUSED_PORT).toPeerKey())
            val held = ArrayList<StackSocket>(HELD)
            try {
                repeat(HELD) {
                    held +=
                        openClientLink(io, bind, peer, SocketBuffers.Default, UdpBatching.Newest, FirstPin.Default, EVERY_ROUTE)
                }
                val lost = ArrayList<String>()
                repeat(DRAWS) {
                    try {
                        openClientLink(io, bind, peer, SocketBuffers.Default, UdpBatching.Newest, FirstPin.Default, EVERY_ROUTE).close()
                    } catch (refused: Exception) {
                        lost += refused.toString()
                    }
                }
                assertTrue(
                    lost.isEmpty(),
                    "${lost.size} of $DRAWS draws lost against the $HELD sockets held to the peer: ${lost.distinct()}",
                )
            } finally {
                held.forEach { it.close() }
            }
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        const val UNUSED_PORT = 9998
        const val ECHO_BYTES = 600
        const val HELD = 250
        const val DRAWS = 2000
        val WAIT = 10.seconds
    }
}
