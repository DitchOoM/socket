@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.AllowedNetworks
import com.ditchoom.address.AroundVpn
import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.Host
import com.ditchoom.address.InterfaceKind
import com.ditchoom.address.Port
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.core.conn.MoveAsk
import com.ditchoom.quic.quiche.core.demux.withCoreEchoServer
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.MoveRefusal
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.NetworkPin
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.udp.NwRequiredInterface
import com.ditchoom.udp.UdpConnectException
import com.ditchoom.udp.UdpSocket
import com.ditchoom.udp.connect
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A core connection pinned to a radio on Apple: its first Network.framework connection is required to use that radio's
 * interface type, and rides it, or fails at once and typed where the host has none. A Mac usually has Wi-Fi and never
 * cellular, so each case finds out first and says so when it cannot run.
 */
class AppleCorePinnedRadioTests {
    @Test
    fun eachRadioRequiresItsOwnInterfaceType() =
        recordedBlocking {
            val source = assertIs<RadioSource.Pinnable>(radioSourceOfThisRuntime)
            assertEquals(setOf<NetworkKind.Radio>(NetworkKind.Wifi, NetworkKind.Cellular), source.radios)
            for ((radio, required) in listOf(NetworkKind.Wifi to InterfaceKind.Wifi, NetworkKind.Cellular to InterfaceKind.Cellular)) {
                val taken = assertIs<RadioAnswer.Attached>(source.open(radio).answer(1.seconds))
                assertEquals(NetworkId.KindOnly(radio), taken.pin.id)
                assertEquals(NetworkPin.Kind(required), taken.pin.pin)
            }
        }

    @Test
    fun aConnectPinnedToAnAbsentRadioFailsTypedAtOnce() =
        recordedBlocking {
            if (addressOn(NwRequiredInterface.Cellular) != null) {
                println("SKIPPED-VACUOUS: this host has a cellular interface, so a cellular pin is satisfiable here")
                return@recordedBlocking
            }
            val failure =
                assertFailsWith<TransportException> {
                    connectCore(
                        realClock,
                        443,
                        host = DOC_PEER,
                        options = coreTestOptions,
                        networks = AllowedNetworks.only(InterfaceKind.Cellular),
                        loops = realClock.loops,
                    )
                }
            assertEquals(NetworkRefusal.NoneIsHere, assertIs<TransportFailure.Connect.NoAllowedNetwork>(failure.failure).why)
        }

    @Test
    fun aConnectPinnedToWifiCarriesAStreamAndRefusesToMove() =
        recordedBlocking {
            // Loopback is never a Wi-Fi interface, so the server is dialled at this host's own Wi-Fi address.
            val wifiAddress =
                addressOn(NwRequiredInterface.Wifi) ?: run {
                    println("SKIPPED-VACUOUS: this host has no Wi-Fi interface with a route")
                    return@recordedBlocking
                }
            withCoreEchoServer(realClock, bind = PeerKey.v4(0, 0L)) { server ->
                val client =
                    connectCore(
                        realClock,
                        server.port,
                        host = wifiAddress,
                        options = coreTestOptions,
                        networks = AllowedNetworks.only(InterfaceKind.Wifi),
                        loops = realClock.loops,
                    )
                try {
                    val carried = client.parts.carried.read()
                    assertEquals(
                        NetworkPin.Kind(InterfaceKind.Wifi),
                        assertIs<SocketPin.Network>(carried.pin).pin,
                    )
                    val payload = Random(5).nextBytes(16 * 1024)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                    val asked = client.parts.migrate(PeerKey.v4(0, 0L), RttPrior.CONFIGURED, NetworkId.Unidentified)
                    assertSame(MoveRefusal.Pinned, assertIs<MoveAsk.Refused>(asked).why)
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
        }

    /** The address this host sends from on an interface of [kind], or `null` when it has none. */
    private suspend fun addressOn(kind: NwRequiredInterface): String? {
        val probe =
            try {
                UdpSocket.connect(
                    Dial.HostPort(Host(DOC_PEER), Port(9)),
                    BindTo.Ephemeral,
                    1500.bytes,
                    BufferFactory.deterministic(),
                    kind,
                    AroundVpn.Allowed,
                )
            } catch (e: UdpConnectException) {
                return null
            }
        try {
            return probe.localAddress.fold(known = {
                it.ip.toString()
            }, unknown = { throw AssertionError("a ready connection reported no local address") })
        } finally {
            probe.close()
        }
    }

    private companion object {
        /** RFC 5737 TEST-NET-1: a connected UDP socket sends nothing, so it is never contacted. */
        const val DOC_PEER = "192.0.2.1"
    }
}
