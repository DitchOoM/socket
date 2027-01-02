@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.InterfaceIndex
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.address.Zone
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.receive
import com.ditchoom.outcome.getOrElse
import com.ditchoom.testkit.udp.Rfc9443Claims
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * The law of [SocketAddress] as a map key, for the implementation of whichever platform runs this: one that the platform made (looked up,
 * bound, or the sender of a datagram) and one an app wrote are equal in both directions and hash alike when they name one endpoint.
 */
class SocketAddressEqualityTests {
    private fun assertOneEndpoint(
        a: SocketAddress,
        b: SocketAddress,
    ) {
        assertTrue(a == b, "$a (${a::class.simpleName}) == $b (${b::class.simpleName})")
        assertTrue(b == a, "$b (${b::class.simpleName}) == $a (${a::class.simpleName})")
        assertEquals(a.hashCode(), b.hashCode(), "one hash for $a and $b")
        assertTrue(a in setOf(b) && b in setOf(a), "each finds the other in a set")
    }

    private suspend fun ofPlatform(
        ip: IpAddress,
        port: Int,
    ): SocketAddress = resolved(Host.Literal(ip), Port(port))

    private fun udpTest(body: suspend CoroutineScope.() -> Unit) =
        runTest(timeout = 60.seconds) { withContext(Dispatchers.Default) { withTimeout(20_000) { body() } } }

    @Test
    fun anAddressOfThePlatformIsTheOneAnAppWrites() =
        udpTest {
            for (ip in written) {
                assertOneEndpoint(ofPlatform(ip, 3478), SocketAddress(ip, Port(3478)))
                assertOneEndpoint(ofPlatform(ip, 3478), ofPlatform(ip, 3478))
                assertNotEquals(ofPlatform(ip, 3478), SocketAddress(ip, Port(3479)), "another port of $ip")
            }
            for ((i, one) in written.withIndex()) {
                for (other in written.drop(i + 1)) {
                    assertNotEquals(ofPlatform(one, 3478), SocketAddress(other, Port(3478)), "$one and $other")
                    assertNotEquals(SocketAddress(other, Port(3478)), ofPlatform(one, 3478), "$other and $one")
                }
            }
        }

    /** A dual-stack socket names an IPv4 sender by its IPv4-mapped IPv6 address; the app wrote the IPv4 one. */
    @Test
    fun anIpv4AddressIsItsMappedOne() =
        udpTest {
            val v4 = IpAddress("192.0.2.7")
            val mapped = IpAddress("::ffff:192.0.2.7")
            assertOneEndpoint(SocketAddress(v4, Port(9)), SocketAddress(mapped, Port(9)))
            assertOneEndpoint(ofPlatform(v4, 9), SocketAddress(mapped, Port(9)))
            assertOneEndpoint(ofPlatform(mapped, 9), SocketAddress(v4, Port(9)))
        }

    @Test
    fun theSenderOfADatagramIsTheAddressAnAppWrites() =
        udpTest {
            val a = UdpSocket.bind(BindTo.at(LOOPBACK, LocalPort.Ephemeral), bufferFactory = datagramMemory())
            val b = UdpSocket.bind(BindTo.at(LOOPBACK, LocalPort.Ephemeral), bufferFactory = datagramMemory())
            try {
                assertOneEndpoint(b.localAddress, SocketAddress(LOOPBACK, b.localAddress.port))
                assertEquals(DatagramSend.Sent, b.send(a.localAddress, startingWith(1)))
                val sender = assertIs<DatagramReceipt.Received<SocketAddress>>(a.receive { it.peer }).value
                assertOneEndpoint(sender, SocketAddress(LOOPBACK, b.localAddress.port))
            } finally {
                a.close()
                b.close()
            }
        }

    /** The relay is written by its address and port, as a TURN server is; its ChannelData is TURN's and no other claim's. */
    @Test
    fun aRelayWrittenByAddressAndPortIsFoundByItsDatagrams() =
        udpTest {
            val relay = UdpSocket.bind(BindTo.at(LOOPBACK, LocalPort.Ephemeral), bufferFactory = datagramMemory())
            val relays = setOf(SocketAddress(LOOPBACK, relay.localAddress.port))
            val shared =
                UdpSocket
                    .bind(BindTo.at(LOOPBACK, LocalPort.Ephemeral), bufferFactory = datagramMemory())
                    .share(this, bufferFactory = datagramMemory()) {
                        val beside = Cover((FirstBytes.of(64, 79) as FirstBytes.Made.Ok).bytes, ClaimSources.AnyExcept(relays))
                        val notTurn = claim(ChannelClaim("QUIC", listOf(beside)))
                        claim(Rfc9443Claims.turnChannel(relays)) to notTurn
                    }.getOrElse { throw AssertionError("refused: $it") }
            try {
                assertEquals(DatagramSend.Sent, relay.send(shared.localAddress, startingWith(0x45)))
                val first = withTimeout(5.seconds) { shared.handles.first.receive { it.payload.readByte() } }
                assertEquals(0x45, assertIs<DatagramReceipt.Received<Byte>>(first).value)
            } finally {
                shared.close()
                relay.close()
            }
        }

    private fun startingWith(first: Int): PlatformBuffer =
        BufferFactory.Default.allocate(4.bytes).apply {
            writeByte(first.toByte())
            repeat(3) { writeByte(it.toByte()) }
            resetForRead()
        }

    private companion object {
        val LOOPBACK: IpAddress = IpAddress.LoopbackV4

        /** Every pair of these names two endpoints. */
        val written =
            listOf(
                IpAddress("192.0.2.7"),
                IpAddress("192.0.2.8"),
                IpAddress("2001:db8::1"),
                IpAddress("::1"),
                IpAddress.V6(LINK_LOCAL, 1L),
                IpAddress.V6(LINK_LOCAL, 1L, Zone.Index(InterfaceIndex(1L))),
                IpAddress.V6(LINK_LOCAL, 1L, Zone.Index(InterfaceIndex(2L))),
            )
    }
}

/** `fe80::/64`. */
private const val LINK_LOCAL = -0x180000000000000L
