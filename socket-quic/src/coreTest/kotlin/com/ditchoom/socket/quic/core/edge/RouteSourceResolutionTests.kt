@file:OptIn(ExperimentalDatagramApi::class, InternalQuicApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.buffer.flow.LocalAddress
import com.ditchoom.buffer.flow.SocketAddress
import com.ditchoom.socket.quic.ConnectedUdpOpener
import com.ditchoom.socket.quic.InternalQuicApi
import com.ditchoom.socket.quic.LocalEndpointSupport
import com.ditchoom.socket.quic.RouteProbeFailure
import com.ditchoom.socket.quic.RouteSource
import com.ditchoom.socket.quic.UdpSocketChannelFactory
import com.ditchoom.socket.quic.UnresolvedRouteSourceException
import com.ditchoom.socket.quic.hostSockAddrLayout
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.udp.SocketAddressCodec
import com.ditchoom.socket.udp.UdpSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A route source that cannot be resolved is an answer, not a `null` that binds the wildcard: the primary socket a
 * connection starts on binds the address the route resolved, or its open fails typed.
 *
 * Each test drives one way the route probe can end through a [ScriptedConnectedUdpOpener], because none of those
 * conditions can be provoked on a real host on demand. The primary socket itself is always served for real.
 */
class RouteSourceResolutionTests {
    /** With the probe refused and the real connect serviceable, the primary open fails typed instead of binding the wildcard. */
    @Test
    fun aRefusedRouteProbeFailsThePrimaryOpenRatherThanBindingTheWildcard() =
        recordedBlocking {
            val peer = UdpSocket.resolve("127.0.0.1", PEER_PORT)
            val refusal = IllegalStateException("no descriptor left for the route probe")
            val opener = ScriptedConnectedUdpOpener(peer.port, ProbeAnswer.Refuse(refusal))

            val opened = runCatching { factoryFor(peer, opener).openPrimaryChannel() }
            opened.getOrNull()?.let { channel ->
                runCatching { channel.close() }
                fail(
                    "the primary open bound ${channel.localAddress} after the route probe was refused with " +
                        "\"${refusal.message}\": it asked for localHost=${opener.primaryBinds.single()}",
                )
            }
            val failure = assertIs<UnresolvedRouteSourceException>(opened.exceptionOrNull())
            val reason = assertIs<RouteProbeFailure.ProbeRefused>(failure.reason)
            assertSame(refusal, reason.cause, "the platform's own refusal must survive as the cause")
            assertEquals(emptyList(), opener.primaryBinds, "no socket may be opened once the route is unresolved")
        }

    /** The positive control: with the probe served for real the route resolves and the primary socket binds that address. */
    @Test
    fun aServedRouteProbeResolvesTheSourceThePrimarySocketThenBinds() =
        recordedBlocking {
            val peer = UdpSocket.resolve("127.0.0.1", PEER_PORT)
            val opener = ScriptedConnectedUdpOpener(peer.port, ProbeAnswer.Serve)
            val factory = factoryFor(peer, opener)

            assertEquals(RouteSource.Resolved("127.0.0.1"), factory.routeSourceAddress())

            val channel = factory.openPrimaryChannel()
            try {
                assertEquals(listOf<String?>("127.0.0.1"), opener.primaryBinds, "the primary socket binds the address the route resolved")
                assertEquals("127.0.0.1", channel.localAddress.orNull()?.host)
            } finally {
                channel.close()
            }
        }

    /** A probe that connects but cannot say where from is unresolved, and the probe socket is closed regardless. */
    @Test
    fun aProbeThatReportsNoLocalAddressIsUnresolved() =
        recordedBlocking {
            val peer = UdpSocket.resolve("127.0.0.1", PEER_PORT)
            val opener = ScriptedConnectedUdpOpener(peer.port, ProbeAnswer.Report(LocalAddress.Unknown))

            val source = factoryFor(peer, opener).routeSourceAddress()

            assertEquals(RouteSource.Unresolved(RouteProbeFailure.SourceAddressUnknown), source)
            assertTrue(opener.probeChannels.single().closed, "the probe socket must be closed whatever it reported")
        }

    /** A probe that reports the wildcard is unresolved: binding that is the unnamed bind the probe exists to avoid. */
    @Test
    fun aProbeThatReportsTheWildcardIsUnresolved() =
        recordedBlocking {
            val peer = UdpSocket.resolve("127.0.0.1", PEER_PORT)
            for (wildcard in listOf("0.0.0.0", "::", "0:0:0:0:0:0:0:0")) {
                val reported = SocketAddress.ofLiteral(wildcard, 54321)
                val opener = ScriptedConnectedUdpOpener(peer.port, ProbeAnswer.Report(LocalAddress.of(reported)))

                val source = factoryFor(peer, opener).routeSourceAddress()

                assertEquals(
                    RouteSource.Unresolved(RouteProbeFailure.SourceAddressUnnamed(reported.host)),
                    source,
                    "a probe reporting $wildcard names no interface, so binding it is the unnamed bind",
                )
            }
        }

    /** Where the platform names the endpoint itself nothing is probed for, and the primary open asks for no source. */
    @Test
    fun aPlatformThatAssignsTheEndpointBindsUnnamedAndNeverProbes() =
        recordedBlocking {
            val peer = UdpSocket.resolve("127.0.0.1", PEER_PORT)
            val opener = ScriptedConnectedUdpOpener(peer.port, ProbeAnswer.Refuse(IllegalStateException("no probe here")))
            val factory = factoryFor(peer, opener, LocalEndpointSupport.PlatformAssigned)

            assertEquals(RouteSource.PlatformAssigned, factory.routeSourceAddress())

            val channel = factory.openPrimaryChannel()
            try {
                assertEquals(emptyList(), opener.probes, "a platform-assigned endpoint is not probed for")
                assertEquals(listOf<String?>(null), opener.primaryBinds, "the platform picks the endpoint, so the open asks for none")
            } finally {
                channel.close()
            }
        }

    private fun factoryFor(
        peer: SocketAddress,
        opener: ConnectedUdpOpener,
        support: LocalEndpointSupport = LocalEndpointSupport.Bindable,
    ) = UdpSocketChannelFactory(
        peer = peer,
        codec = SocketAddressCodec(hostSockAddrLayout),
        bufferFactory = BufferFactory.Default,
        recvBufferFactory = BufferFactory.Default,
        receiveBufferSize = DATAGRAM,
        localEndpointSupport = support,
        openChannel = opener,
    )

    private companion object {
        /** The peer's port: not the probe's own, and not one anything answers on, since a connected UDP socket sends nothing. */
        const val PEER_PORT = 9999
        const val DATAGRAM = 1500
    }
}
