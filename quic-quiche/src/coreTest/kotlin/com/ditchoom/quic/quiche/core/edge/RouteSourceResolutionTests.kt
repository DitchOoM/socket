@file:OptIn(ExperimentalDatagramApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.quiche.ConnectedUdpOpener
import com.ditchoom.quic.quiche.LocalEndpointSupport
import com.ditchoom.quic.quiche.RouteProbeFailure
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.quic.quiche.UnresolvedRouteSourceException
import com.ditchoom.quic.quiche.hostSockAddrLayout
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.UdpSocket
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
            val peer = UdpSocket.resolve(Host("127.0.0.1"), Port(PEER_PORT)).getOrElse { error("$it") }
            val refusal = IllegalStateException("no descriptor left for the route probe")
            val opener = ScriptedConnectedUdpOpener(peer.port.number, ProbeAnswer.Refuse(refusal))

            val opened = runCatching { factoryFor(peer, opener).openPrimaryChannel() }
            opened.getOrNull()?.let { channel ->
                // swallowed-cause-ok: best-effort close in cleanup; what the test asserts has already been read
                runCatching { channel.close() }
                fail(
                    "the primary open bound ${channel.localAddress} after the route probe was refused with " +
                        "\"${refusal.message}\": it asked to bind ${opener.primaryBinds.single()}",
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
            val peer = UdpSocket.resolve(Host("127.0.0.1"), Port(PEER_PORT)).getOrElse { error("$it") }
            val opener = ScriptedConnectedUdpOpener(peer.port.number, ProbeAnswer.Serve)
            val factory = factoryFor(peer, opener)

            assertEquals(RouteSource.Resolved("127.0.0.1"), factory.routeSourceAddress())

            val channel = factory.openPrimaryChannel()
            try {
                assertEquals(
                    listOf(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral)),
                    opener.primaryBinds,
                    "the primary socket binds the address the route resolved",
                )
                assertEquals(
                    "127.0.0.1",
                    channel.localAddress.fold(known = { it.ip.toString() }, unknown = { "unknown" }),
                )
            } finally {
                channel.close()
            }
        }

    /** A probe that connects but cannot say where from is unresolved, and the probe socket is closed regardless. */
    @Test
    fun aProbeThatReportsNoLocalAddressIsUnresolved() =
        recordedBlocking {
            val peer = UdpSocket.resolve(Host("127.0.0.1"), Port(PEER_PORT)).getOrElse { error("$it") }
            val opener = ScriptedConnectedUdpOpener(peer.port.number, ProbeAnswer.Report(LocalAddress.Unknown))

            val source = factoryFor(peer, opener).routeSourceAddress()

            assertEquals(RouteSource.Unresolved(RouteProbeFailure.SourceAddressUnknown), source)
            assertTrue(opener.probeChannels.single().closed, "the probe socket must be closed whatever it reported")
        }

    /** A probe that reports the wildcard is unresolved: binding that is the unnamed bind the probe exists to avoid. */
    @Test
    fun aProbeThatReportsTheWildcardIsUnresolved() =
        recordedBlocking {
            val peer = UdpSocket.resolve(Host("127.0.0.1"), Port(PEER_PORT)).getOrElse { error("$it") }
            for (wildcard in listOf("0.0.0.0", "::", "0:0:0:0:0:0:0:0")) {
                val reported = SocketAddress(IpAddress(wildcard), Port(54321))
                val opener = ScriptedConnectedUdpOpener(peer.port.number, ProbeAnswer.Report(LocalAddress.of(reported)))

                val source = factoryFor(peer, opener).routeSourceAddress()

                assertEquals(
                    RouteSource.Unresolved(RouteProbeFailure.SourceAddressUnnamed(reported.ip.toString())),
                    source,
                    "a probe reporting $wildcard names no interface, so binding it is the unnamed bind",
                )
            }
        }

    /** Where the platform names the endpoint itself nothing is probed for, and the primary open asks for no source. */
    @Test
    fun aPlatformThatAssignsTheEndpointBindsUnnamedAndNeverProbes() =
        recordedBlocking {
            val peer = UdpSocket.resolve(Host("127.0.0.1"), Port(PEER_PORT)).getOrElse { error("$it") }
            val opener = ScriptedConnectedUdpOpener(peer.port.number, ProbeAnswer.Refuse(IllegalStateException("no probe here")))
            val factory = factoryFor(peer, opener, LocalEndpointSupport.PlatformAssigned)

            assertEquals(RouteSource.PlatformAssigned, factory.routeSourceAddress())

            val channel = factory.openPrimaryChannel()
            try {
                assertEquals(emptyList(), opener.probes, "a platform-assigned endpoint is not probed for")
                assertEquals(listOf(BindTo.Ephemeral), opener.primaryBinds, "the platform picks the endpoint, so the open asks for none")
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
