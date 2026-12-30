package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.Zone
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.InterfaceState
import com.ditchoom.network.NetworkInterfaceInfo
import com.ditchoom.network.listNetworkInterfaces
import com.ditchoom.outcome.getOrElse
import com.ditchoom.quic.Alpn
import com.ditchoom.quic.bindQuic
import com.ditchoom.quic.connectQuic
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.Quiche
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.core.testing.withScope
import com.ditchoom.quic.quiche.isSameEnd
import com.ditchoom.quic.quiche.peerKeyAt
import com.ditchoom.quic.quiche.toIpAddress
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.connectionScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A link-local address is reached over the interface its zone names, and a QUIC client and server take it typed: `Host.Literal` and
 * [BindTo.at] of an [IpAddress] parsed with its zone, by name or by index. The zone once ended at the core's own key of the address, so the
 * system was asked for the address on no interface in particular and had no route to it.
 */
class ZonedAddressDialTests {
    private val alpn = Alpn("test")
    private val options = coreTestOptions.withCertificateCheck(QuicCertificateCheck.Skipped)

    /** A link-local address of this host that it reaches itself on: Darwin's loopback has one; elsewhere an interface's own. */
    private suspend fun linkLocal(): Pair<IpAddress.V6, NetworkInterfaceInfo>? =
        listNetworkInterfaces()
            .filter { it.state is InterfaceState.Up }
            // A VPN's or a peer-to-peer radio's interface does not carry what this host sends itself.
            .filterNot { it.name.startsWith("utun") || it.name.startsWith("awdl") || it.name.startsWith("llw") }
            .sortedByDescending { it.state == InterfaceState.Up.Loopback }
            .firstNotNullOfOrNull { found ->
                found.addresses
                    .mapNotNull { it.withoutZone() as? IpAddress.V6 }
                    .firstOrNull { (it.hi ushr 54) == 0x3FAL }
                    ?.let { it to found }
            }

    @Test
    fun aLinkLocalServerIsDialledByItsZonesNameAndIndex(): Unit =
        recordedBlocking<Unit> {
            val (address, on) = linkLocal() ?: return@recordedBlocking println("NOT RUN: this host has no link-local IPv6 address")
            val byName = IpAddress("$address%${on.name}")
            val byIndex = IpAddress("$address%${on.index.value}")
            for (served in listOf(byName, byIndex)) {
                connectionScope {
                    val listener =
                        bindQuic(Quiche, BindTo.at(served, LocalPort.Ephemeral), alpn, platformTlsConfig(), options.forServer())
                            .getOrElse { fail("not bound to $served: $it") }
                    val serving = launch { listener.serve { } }
                    try {
                        for (dialled in listOf(byName, byIndex)) {
                            connectQuic(Quiche, Dial.HostPort(Host.Literal(dialled), listener.port), alpn, options)
                                .getOrElse { fail("no connection to $dialled: $it") }
                                .close()
                        }
                    } finally {
                        listener.closeAll()
                        serving.join()
                    }
                }
            }
        }

    @Test
    fun aZoneOfNoInterfaceIsATypedFailureAtOnce(): Unit =
        recordedBlocking<Unit> {
            connectionScope {
                val nowhere = IpAddress("fe80::1%nosuch0")
                val failed =
                    connectQuic(Quiche, Dial.HostPort(Host.Literal(nowhere), Port(4433)), alpn, options)
                        .fold({ fail("connected to $nowhere") }, { it })
                assertIs<TransportFailure.Connect.HostUnreachable>(assertIs<Unreachable>(failed).why)
            }
        }

    /** One with a zone of no interface, and one of a documentation range (RFC 5737): neither is this host's. */
    @Test
    fun aServersAddressThisHostDoesNotHaveIsATypedFailure(): Unit =
        recordedBlocking<Unit> {
            for (elsewhere in listOf(IpAddress("fe80::1%nosuch0"), IpAddress("192.0.2.1"))) {
                connectionScope {
                    val unbound =
                        bindQuic(Quiche, BindTo.at(elsewhere, LocalPort.Ephemeral), alpn, platformTlsConfig(), options.forServer())
                            .fold({ fail("bound to $elsewhere") }, { it })
                    assertIs<NotBound>(unbound, "$elsewhere")
                }
            }
        }

    @Test
    fun theCoresKeyOfAnAddressKeepsItsInterface() {
        val address = IpAddress("fe80::1%7") as IpAddress.V6
        val key = address.peerKeyAt(443)
        assertEquals(7, key.scope, "the socket is not told the interface")
        assertEquals<IpAddress>(address, key.toIpAddress())
        assertEquals(Zone.None, (IpAddress("fe80::1").peerKeyAt(443).toIpAddress() as IpAddress.V6).zone)
    }

    @Test
    fun aKeyWithNoInterfaceIsTheSameEndOnAnyAndTwoInterfacesAreTwoEnds() {
        val none = PeerKey.v6(443, 0xFE80L shl 48, 1L)
        val four = none.withScope(4)
        assertTrue(none.isSameEnd(four) && four.isSameEnd(none) && four.isSameEnd(four))
        assertFalse(four.isSameEnd(none.withScope(5)))
        assertFalse(four.isSameEnd(none.withPort(444)))
    }
}
