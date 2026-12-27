@file:OptIn(ExperimentalDatagramApi::class, InternalQuicApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.quic.quiche.LocalEndpointSupport
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.UdpSocketChannelFactory
import com.ditchoom.quic.quiche.hostSockAddrLayout
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.SocketAddressCodec
import com.ditchoom.udp.UdpSocket
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The factory the core client asks where its route leaves from declares [LocalEndpointSupport.Bindable], and the route
 * probe names the address a loopback peer is reached from, which the primary socket then binds.
 */
class CoreLocalEndpointSupportTests {
    /** The factory [coreConnect] builds for a peer on loopback. */
    private suspend fun factoryFor(port: Int) =
        UdpSocketChannelFactory(
            UdpSocket.resolve(Host("127.0.0.1"), Port(port)).getOrElse { error("$it") },
            SocketAddressCodec(hostSockAddrLayout),
            BufferFactory.Default,
            BufferFactory.Default,
            MAX_DATAGRAM,
            LocalEndpointSupport.Bindable,
        )

    @Test
    fun theRouteProbeNamesTheAddressALoopbackPeerIsReachedFrom() =
        recordedBlocking<Unit> {
            val factory = factoryFor(PEER_PORT)

            assertEquals(LocalEndpointSupport.Bindable, factory.localEndpointSupport)
            assertEquals(RouteSource.Resolved("127.0.0.1"), factory.routeSourceAddress())
        }

    @Test
    fun thePrimaryChannelIsBoundToTheAddressTheRouteNames() =
        recordedBlocking<Unit> {
            val channel = factoryFor(PEER_PORT).openPrimaryChannel()
            try {
                assertEquals(
                    "127.0.0.1",
                    channel.localAddress.fold(known = { it.ip.toString() }, unknown = { "unknown" }),
                )
            } finally {
                channel.close()
            }
        }

    private companion object {
        /** The peer's port: a connected UDP socket is opened toward it, and nothing is sent. */
        const val PEER_PORT = 9
        const val MAX_DATAGRAM = 1500
    }
}
