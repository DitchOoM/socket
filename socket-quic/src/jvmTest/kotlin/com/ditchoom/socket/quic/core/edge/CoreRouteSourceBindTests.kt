package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ReadPolicy
import com.ditchoom.buffer.flow.WritePolicy
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.RouteProbeFailure
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.UnresolvedRouteSourceException
import com.ditchoom.socket.quic.core.conn.AccessGuard
import com.ditchoom.socket.quic.core.conn.MismatchResponse
import com.ditchoom.socket.quic.core.demux.withCoreEchoServer
import com.ditchoom.socket.quic.core.loop.JdkViewsMade
import com.ditchoom.socket.quic.core.loop.LoopIo
import com.ditchoom.socket.quic.core.loop.jdkViewsOf
import com.ditchoom.socket.quic.core.ready.jdkStackOfThisRuntime
import com.ditchoom.socket.quic.core.testing.FakeIo
import com.ditchoom.socket.quic.core.testing.SocketView
import com.ditchoom.socket.quic.core.udp.DatagramBatchIo
import com.ditchoom.socket.quic.core.udp.SocketBuffers
import com.ditchoom.socket.quic.core.udp.SocketPeer
import com.ditchoom.socket.quic.core.udp.toPathKey
import com.ditchoom.socket.quic.loadQuicheApi
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.testsuite.quic.skipOnMissingNativeLib
import com.ditchoom.socket.udp.ERRNO_NOT_SURFACED
import com.ditchoom.socket.udp.UdpConnectError
import com.ditchoom.socket.udp.UdpConnectException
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
        var last: DatagramBatchIo = FakeIo()

        fun wrap(io: DatagramBatchIo): DatagramBatchIo =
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
                host = LOOPBACK,
                port = port,
                serverName = "localhost",
                options = coreTestOptions,
                factory = BufferFactory.Default,
                api = loadQuicheApi(),
                deadline = ConnectDeadline.after(WAIT),
                readPolicy = ReadPolicy.Bounded(WAIT),
                writePolicy = WritePolicy.Bounded(WAIT),
                wrapIo = opened::wrap,
                routeSource = { routeSource() },
                flight = TEST_FLIGHT,
                access = AccessGuard.Unguarded,
            )
        }

    private fun quiche(test: suspend () -> Unit) = recordedBlocking { skipOnMissingNativeLib(CoreRouteSourceBindTests::class) { test() } }

    @Test
    fun theClientsSocketBindsTheRouteSourceAddressAndEchoes() =
        quiche {
            withCoreEchoServer { server ->
                val opened = Opened()
                var asked = 0
                val client = connect(server.port, opened) { RouteSource.Resolved(LOOPBACK).also { asked++ } }
                assertEquals(1, asked, "the route was asked once")
                assertEquals(1, opened.count)
                val bound = assertIs<PathKey>(SocketView.of(opened.last).local())
                assertEquals(InetSocketAddress(LOOPBACK, bound.port).toPathKey(), bound, "the socket is bound to the route's source")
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
            withCoreEchoServer { server ->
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
    fun aSocketBoundToTheRouteSourceNeverLosesADrawToTheSocketsAlreadyHeldToThePeer() {
        val io = LoopIo.Jdk((jdkViewsOf(jdkStackOfThisRuntime(), emptyList()) as JdkViewsMade.Made).views)
        val bind = InetSocketAddress(LOOPBACK, 0).toPathKey()
        val peer = SocketPeer.Connected(InetSocketAddress(LOOPBACK, UNUSED_PORT).toPathKey())
        val held = ArrayList<StackSocket.Jdk>(HELD)
        try {
            repeat(HELD) { held += openJdkSocket(io, bind, peer, SocketBuffers.Default, FirstPin.Default) }
            val lost = ArrayList<String>()
            repeat(DRAWS) {
                try {
                    closeJdkSocket(openJdkSocket(io, bind, peer, SocketBuffers.Default, FirstPin.Default).socket)
                } catch (refused: java.io.IOException) {
                    lost += refused.toString()
                }
            }
            assertTrue(lost.isEmpty(), "${lost.size} of $DRAWS draws lost against the $HELD sockets held to the peer: ${lost.distinct()}")
        } finally {
            held.forEach { closeJdkSocket(it.socket) }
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
