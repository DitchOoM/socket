@file:OptIn(
    InternalIoApi::class,
    ExperimentalForeignApi::class,
    ExperimentalNativeApi::class,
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
import com.ditchoom.io.datagram.Fragmentation
import com.ditchoom.io.datagram.PathEpoch
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.io.datagram.RecordOutcome
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.testkit.udp.CopiedDatagram
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.testshared.onAPortNoSystemHandsOut
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.OnePeerDatagramChannel
import com.ditchoom.transport.datagram.close
import com.ditchoom.udp.nw.nw_udp_create
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import platform.Network.nw_connection_copy_endpoint
import platform.Network.nw_connection_copy_parameters
import platform.Network.nw_connection_create
import platform.Network.nw_connection_t
import platform.Network.nw_endpoint_create_host
import platform.Network.nw_parameters_set_local_endpoint
import kotlin.experimental.ExperimentalNativeApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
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
        val rig = LinkRig(linkTo(to))
        try {
            val ports = mutableListOf(rig.local.port)
            repeat(ROUNDS) { round ->
                rig.queue(PeerKey.Unknown, bytesOf(1))
                assertEquals(listOf<RecordOutcome>(RecordOutcome.Sent), rig.flush())
                val asked = waitFor("round $round, last port ${ports.last()}: the peer hears what the link sent") { peer.nextDatagram() }
                ports += asked.peer.port.number
                peer.answer(asked.peer, datagramWith())
                val empty = waitFor("round $round, port ${ports.last()}: the link hears the empty answer") { rig.receive(1) }
                assertEquals(emptyList(), empty.single().second)
            }
            rig.queue(PeerKey.Unknown, bytesOf(1))
            rig.flush()
            val last = waitFor("after the last round, last port ${ports.last()}: the peer hears what the link sent") { peer.nextDatagram() }
            peer.answer(last.peer, datagramWith(7, 8))
            val content = waitFor("after the last round, port ${last.peer.port.number}: the link hears the answer") { rig.receive(1) }
            assertEquals(listOf<Byte>(7, 8), content.single().second)
            assertEquals(PathEpoch.First, rig.link.pathEpoch, "the route is the one it was")
            ports
        } finally {
            rig.close()
        }
    }

/** The same to a connected channel: the port the peer heard each time. */
internal fun aSocketGoesOn(): List<Int> =
    withPeer(IpFamily.V4) { peer ->
        val client = channelTo(peer.localAddress.port.number)
        try {
            val ports = ArrayList<Int>()
            repeat(ROUNDS) { round ->
                assertSame(DatagramSend.Sent, client.send(datagramWith(1)))
                val asked = waitFor("round $round, ports $ports: the peer hears what the channel sent") { peer.nextDatagram() }
                ports += asked.peer.port.number
                peer.answer(asked.peer, datagramWith())
                val empty = waitFor("round $round, port ${ports.last()}: the channel hears the empty answer") { client.nextDatagram() }
                assertEquals(0, empty.payload.remaining())
            }
            assertTrue(client.isOpen)
            client.send(datagramWith(1))
            val last = waitFor("after the last round, ports $ports: the peer hears what the channel sent") { peer.nextDatagram() }
            peer.answer(last.peer, datagramWith(7, 8))
            val content =
                waitFor("after the last round, port ${last.peer.port.number}: the channel hears the answer") { client.nextDatagram() }
            assertEquals(2, content.payload.remaining())
            ports
        } finally {
            client.close()
        }
    }

/**
 * A link to [peer]. Between a connection and its replacement the port belongs to nobody, and a port of the system's choice is one the system may
 * hand to another process in that moment (NwPortTakenTests): on macOS the link has one that no system hands out. The iOS simulator gives nobody
 * the port they ask for, so there it is the engine's own.
 */
private fun linkTo(peer: PeerKey): Opened.Link {
    if (!portsAreKept) {
        val here = if (peer.family == PeerFamily.V6) loopback6() else loopback4()
        return openOn(DarwinDatagramEngine(BufferFactory.deterministic()), specOf(here, Peering.OnePeer(peer)))
    }
    val host = if (peer.family == PeerFamily.V6) "::1" else "127.0.0.1"
    return onAPortNoSystemHandsOut { port ->
        val link = NwDatagramLink(connectionFrom(host, port, peer.port), peer, Fragmentation.Allowed, LeavesFrom.ItsPaths)
        val standing = link.standingAt(link.start(NwDatagramEngine.OPEN_BOUND_NANOS))
        val opened = assertIs<Opened.Link>(assertIs<NwStanding.Done>(standing).opened)
        if (opened.local.port != port) {
            // Network.framework leaves a connection whose port is held waiting (NwPortTakenTests), it does not give another: a ready one
            // that reports a different port, or none yet (0), is something else, and the test says what it saw.
            val reported = opened.local
            link.close()
            fail(
                "a ready connection asked for port $port from the loopback toward ${peer.port} reports local ${reported.family} port ${reported.port}",
            )
        }
        opened
    }
}

/** A channel to [peerPort] on the IPv4 loopback, from a port as [linkTo] has it. */
private suspend fun channelTo(peerPort: Int): OnePeerDatagramChannel {
    val to = Dial("127.0.0.1", peerPort)
    if (!portsAreKept) return UdpSocket.connect(to)
    return onAPortNoSystemHandsOut { port ->
        try {
            UdpSocket.connectNw(to, 1500.bytes, defaultDatagramBufferFactory) { connectionFrom("127.0.0.1", port, peerPort) }
        } catch (e: UdpConnectException) {
            if (e.error is UdpConnectError.AddressInUse) null else throw e
        }
    }
}

private val portsAreKept = Platform.osFamily == OsFamily.MACOSX

/** What the engine makes for a peer, but from [port]. */
private fun connectionFrom(
    host: String,
    port: Int,
    peerPort: Int,
): nw_connection_t {
    val anyPort = nw_udp_create(host, peerPort.toString())
    val parameters = nw_connection_copy_parameters(anyPort)
    nw_parameters_set_local_endpoint(parameters, nw_endpoint_create_host(host, port.toString()))
    return nw_connection_create(nw_connection_copy_endpoint(anyPort), parameters)
}

/** Runs [wait], and says which wait it was when it does not end: the test's bound, or the link waiter's own. */
private suspend fun <T> waitFor(
    what: String,
    wait: suspend () -> T,
): T =
    try {
        wait()
    } catch (e: TimeoutCancellationException) {
        throw AssertionError("nothing came: $what", e)
    } catch (e: AssertionError) {
        throw AssertionError("nothing came: $what", e)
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

internal suspend fun DatagramReceiver.nextDatagram(): CopiedDatagram = assertIs<CopiedReceive.Received>(receiveCopied()).datagram

internal fun AnyPeerDatagramChannel.answer(
    to: SocketAddress,
    payload: PlatformBuffer,
) = assertSame(DatagramSend.Sent, send(to, payload))

internal fun datagramWith(vararg values: Int): PlatformBuffer {
    val buffer = BufferFactory.deterministic().allocate(maxOf(values.size, 1).bytes)
    for (value in values) buffer.writeByte(value.toByte())
    buffer.resetForRead()
    return buffer
}
