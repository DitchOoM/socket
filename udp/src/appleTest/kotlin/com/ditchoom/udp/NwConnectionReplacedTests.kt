@file:OptIn(
    InternalIoApi::class,
    InternalSocketApi::class,
    InternalDatagramLoopApi::class,
    ExperimentalDatagramApi::class,
    ExperimentalSansIoApi::class,
)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dial
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramReceiver
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.udp.CopiedDatagram
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A Network.framework connection that delivers nothing more is replaced under a connected socket, which goes on: every datagram is heard,
 * before the replacement and after it. That the peer hears the same port all along is NwConnectionReplacedPortTests, on macOS.
 */
class NwConnectionReplacedTests {
    @Test
    fun aConnectedLinkHearsEveryDatagramAcrossReplacementsOverIpv4() {
        assertEquals(ROUNDS + 1, aLinkGoesOn(IpFamily.V4).size)
    }

    @Test
    fun aConnectedLinkHearsEveryDatagramAcrossReplacementsOverIpv6() {
        assertEquals(ROUNDS + 1, aLinkGoesOn(IpFamily.V6).size)
    }

    @Test
    fun aConnectedSocketHearsEveryDatagramAcrossReplacements() {
        assertEquals(ROUNDS, aSocketGoesOn().size)
    }
}

private const val ROUNDS = 20

/** [ROUNDS] replacements under a link, a datagram the other way after each: the link's own port, and the one the peer heard each time. */
internal fun aLinkGoesOn(family: IpFamily): List<Int> =
    withPeer(family) { peer ->
        val at = peer.localAddress
        val to = if (family == IpFamily.V6) loopback6(at.port.number) else loopback4(at.port.number)
        val here = if (family == IpFamily.V6) loopback6() else loopback4()
        val rig = LinkRig(openOn(DarwinDatagramEngine(BufferFactory.deterministic()), specOf(here, Peering.OnePeer(to))))
        try {
            val ports = mutableListOf(rig.local.port)
            repeat(ROUNDS) {
                rig.queue(PeerKey.Unknown, bytesOf(1))
                assertEquals(listOf<RecordOutcome>(RecordOutcome.Sent), rig.flush())
                val asked = peer.next()
                ports += asked.peer.port.number
                peer.answer(asked.peer, payload())
                assertEquals(emptyList(), rig.receive(1).single().second)
            }
            rig.queue(PeerKey.Unknown, bytesOf(1))
            rig.flush()
            peer.answer(peer.next().peer, payload(7, 8))
            assertEquals(listOf<Byte>(7, 8), rig.receive(1).single().second)
            assertEquals(PathEpoch.First, rig.link.pathEpoch, "the route is the one it was")
            ports
        } finally {
            rig.close()
        }
    }

/** The same to a connected channel: the port the peer heard each time. */
internal fun aSocketGoesOn(): List<Int> =
    withPeer(IpFamily.V4) { peer ->
        val at = peer.localAddress
        val client = UdpSocket.connect(Dial("127.0.0.1", at.port.number))
        try {
            val ports = ArrayList<Int>()
            repeat(ROUNDS) {
                assertSame(DatagramSend.Sent, client.send(payload(1)))
                val asked = peer.next()
                ports += asked.peer.port.number
                peer.answer(asked.peer, payload())
                assertEquals(0, client.next().payload.remaining())
            }
            assertTrue(client.isOpen)
            client.send(payload(1))
            peer.answer(peer.next().peer, payload(7, 8))
            assertEquals(2, client.next().payload.remaining())
            ports
        } finally {
            client.close()
        }
    }

private fun <T> withPeer(
    family: IpFamily,
    block: suspend (AnyPeerDatagramChannel) -> T,
): T =
    runBlocking {
        withTimeout(60.seconds) {
            val peer = UdpSocket.bind(BindTo.loopback(LocalPort.Ephemeral, family))
            try {
                block(peer)
            } finally {
                peer.close()
            }
        }
    }

private suspend fun DatagramReceiver.next(): CopiedDatagram = assertIs<CopiedReceive.Received>(receiveCopied()).datagram

private fun AnyPeerDatagramChannel.answer(
    to: SocketAddress,
    payload: PlatformBuffer,
) = assertSame(DatagramSend.Sent, send(to, payload))

private fun payload(vararg values: Int): PlatformBuffer {
    val buffer = BufferFactory.deterministic().allocate(maxOf(values.size, 1).bytes)
    for (value in values) buffer.writeByte(value.toByte())
    buffer.resetForRead()
    return buffer
}
