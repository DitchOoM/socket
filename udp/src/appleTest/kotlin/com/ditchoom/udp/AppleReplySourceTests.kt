@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.IpFamily
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.deterministic
import com.ditchoom.io.datagram.DatagramSendError
import com.ditchoom.io.datagram.SourceAddressRejection
import com.ditchoom.testkit.udp.CopiedDatagram
import com.ditchoom.testkit.udp.CopiedReceive
import com.ditchoom.testkit.udp.receiveCopied
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.AnyPeerDatagramChannel
import com.ditchoom.transport.datagram.DatagramCapability
import com.ditchoom.transport.datagram.DatagramSendOptions
import com.ditchoom.transport.datagram.SourceAddress
import com.ditchoom.transport.datagram.Support
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A wildcard-bound Apple socket reports the address each datagram was sent to, and a send that names
 * a source leaves from it — judged by the **receiver's** `recvfrom`, never by what the sender says.
 *
 * The pairs are a loopback client dialing one of this host's interface addresses. Darwin answers a
 * wildcard socket's reply to a local destination *from that destination*: a client on `127.0.0.1`
 * that dialled the interface address gets its reply from `127.0.0.1` unless the source is pinned. So
 * each positive case here is red against a socket that leaves the choice to the kernel, on a host with
 * no alias configured.
 */
class AppleReplySourceTests {
    private val opened = mutableListOf<AnyPeerDatagramChannel>()
    private val factory = BufferFactory.deterministic()

    @AfterTest
    fun tearDown() {
        opened.forEach { runCatching { it.close() } }
        opened.clear()
    }

    @Test
    fun theWildcardSocketAdvertisesBothHalvesOfSourceSelection() =
        runBlocking<Unit> {
            val caps = bind(null).capabilities
            assertTrue(
                (caps[DatagramCapability.LocalAddressReceive] == Support.Present),
                "each datagram must report the address it was sent to",
            )
            assertTrue(
                (caps[DatagramCapability.SourceAddressSelect] == Support.Present),
                "a send must be able to name the source it leaves from",
            )
        }

    @Test
    fun aWildcardSocketReportsTheAddressEachDatagramWasSentTo() =
        runBlocking<Unit> {
            val server = bind(null)
            val port = server.localAddress.port.number
            for ((client, dialled) in pairs()) {
                val sender = bind(client)
                sender.send(resolve(dialled, port), payload())
                val arrived = assertNotNull(server.receiveWithin(RECEIVE_WINDOW), "$client -> $dialled: nothing arrived")
                val local = arrived.localAddress.fold(known = { it }, unknown = { null })
                arrived.payload.freeNativeMemory()
                assertNotNull(local, "$client -> $dialled: the datagram did not report the address it was sent to")
                assertTrue(sameAddress(local, dialled), "$client -> $dialled: reported ${local.ip} as the address it was sent to")
                assertEquals(port, local.port.number, "the reported address carries the socket's own port")
            }
        }

    @Test
    fun aReplyNamingItsSourceLeavesFromItOverIpv4() = replyLeavesFromTheDialledAddress(IpFamily.V4)

    @Test
    fun aReplyNamingItsSourceLeavesFromItOverIpv6() = replyLeavesFromTheDialledAddress(IpFamily.V6)

    private fun replyLeavesFromTheDialledAddress(family: IpFamily) =
        runBlocking<Unit> {
            val (client, dialled) =
                pairs().firstOrNull { it.family == family && it.client != it.dialled }
                    ?: return@runBlocking skip("$family")
            val server = bind(null)
            val port = server.localAddress.port.number
            val sender = bind(client)
            sender.send(resolve(dialled, port), payload())
            val request = assertNotNull(server.receiveWithin(RECEIVE_WINDOW), "the request never arrived")
            request.payload.freeNativeMemory()

            // The kernel's own choice, recorded so a run shows whether the pin below had anything to fix.
            server.send(request.peer, payload())
            val unpinned = assertNotNull(sender.receiveWithin(RECEIVE_WINDOW), "the unpinned reply never arrived")
            unpinned.payload.freeNativeMemory()
            println("[AppleReplySourceTests] $client -> $dialled: an unpinned reply leaves from ${unpinned.peer.ip}")

            server.send(request.peer, payload(), DatagramSendOptions.Default.withSource(SourceAddress.From(resolve(dialled, port))))
            val pinned = assertNotNull(sender.receiveWithin(RECEIVE_WINDOW), "the pinned reply never arrived")
            pinned.payload.freeNativeMemory()
            assertTrue(
                sameAddress(pinned.peer, dialled),
                "$client dialled $dialled; the reply naming $dialled as its source arrived from ${pinned.peer.ip}",
            )
        }

    @Test
    fun aSourceTheHostDoesNotHoldIsRefusedTypedOverIpv4() = unheldSourceIsRefused("127.0.0.1", "192.0.2.1")

    @Test
    fun aSourceTheHostDoesNotHoldIsRefusedTypedOverIpv6() = unheldSourceIsRefused("::1", "2001:db8::1")

    /**
     * An unpinned reply first, so the socket holds a route to the peer: Darwin checks an `IP_PKTINFO`
     * source only when it looks a route up, and sends from any address at all once it has one.
     */
    private fun unheldSourceIsRefused(
        loopback: String,
        unheld: String,
    ) = runBlocking<Unit> {
        val server = bind(null)
        val port = server.localAddress.port.number
        val client = bind(loopback)
        client.send(resolve(loopback, port), payload())
        val request = assertNotNull(server.receiveWithin(RECEIVE_WINDOW), "the request never arrived")
        request.payload.freeNativeMemory()
        server.send(request.peer, payload())
        assertNotNull(client.receiveWithin(RECEIVE_WINDOW), "the warm-up reply never arrived").payload.freeNativeMemory()

        val refused =
            failed("a source this host does not hold must not be sent from") {
                server.send(request.peer, payload(), DatagramSendOptions.Default.withSource(SourceAddress.From(resolve(unheld, ANY_PORT))))
            }
        val error = assertIs<DatagramSendError.SourceAddressUnavailable>(refused)
        assertIs<SourceAddressRejection.NotAssigned>(error.reason, "reported $error")
        val leaked = client.receiveWithin(SILENCE_WINDOW)
        assertNull(leaked?.peer?.ip?.toString(), "a datagram left from ${leaked?.peer?.ip} while the send reported a refusal")
        leaked?.payload?.freeNativeMemory()
    }

    @Test
    fun aSourceOfTheOtherFamilyIsRefused() =
        runBlocking<Unit> {
            for ((loopback, other) in listOf("::1" to "127.0.0.1", "127.0.0.1" to "::1")) {
                val server = bind(null)
                val client = bind(loopback)
                client.send(resolve(loopback, server.localAddress.port.number), payload())
                val request = assertNotNull(server.receiveWithin(RECEIVE_WINDOW), "the request never arrived")
                request.payload.freeNativeMemory()
                val refused =
                    failed("$other cannot be the source of a datagram to $loopback") {
                        server.send(
                            request.peer,
                            payload(),
                            DatagramSendOptions.Default.withSource(SourceAddress.From(resolve(other, ANY_PORT))),
                        )
                    }
                val error = assertIs<DatagramSendError.SourceAddressUnavailable>(refused)
                assertEquals(SourceAddressRejection.WrongFamily, error.reason)
            }
        }

    @Test
    fun aWildcardSourceNamesNoSource() =
        runBlocking<Unit> {
            for ((loopback, wildcard) in listOf("127.0.0.1" to "0.0.0.0", "::1" to "::", "127.0.0.1" to "::")) {
                val server = bind(null)
                val client = bind(loopback)
                client.send(resolve(loopback, server.localAddress.port.number), payload())
                val request = assertNotNull(server.receiveWithin(RECEIVE_WINDOW), "the request never arrived")
                request.payload.freeNativeMemory()
                server.send(
                    request.peer,
                    payload(),
                    DatagramSendOptions.Default.withSource(SourceAddress.From(resolve(wildcard, ANY_PORT))),
                )
                val reply = assertNotNull(client.receiveWithin(RECEIVE_WINDOW), "fromLocal=$wildcard: the reply never arrived")
                reply.payload.freeNativeMemory()
            }
        }

    /** One client per family and pairing: loopback to loopback, and loopback to an interface address. */
    private fun pairs(): List<Dial> {
        val v4 = HostUnicastAddresses.firstNonLoopback(IpFamily.V4)
        val v6 = HostUnicastAddresses.firstNonLoopback(IpFamily.V6)
        if (v4 == null) println("[AppleReplySourceTests] SKIP IPv4 interface pair: no non-loopback IPv4 address")
        if (v6 == null) println("[AppleReplySourceTests] SKIP IPv6 interface pair: no non-loopback IPv6 address")
        return listOfNotNull(
            Dial("127.0.0.1", "127.0.0.1", IpFamily.V4),
            v4?.let { Dial("127.0.0.1", it, IpFamily.V4) },
            Dial("::1", "::1", IpFamily.V6),
            v6?.let { Dial("::1", it, IpFamily.V6) },
        )
    }

    private data class Dial(
        val client: String,
        val dialled: String,
        val family: IpFamily,
    )

    private fun skip(what: String) = println("[AppleReplySourceTests] SKIP $what: this host has no non-loopback $what address")

    private suspend fun bind(host: String?): AnyPeerDatagramChannel =
        UdpSocket
            .bind(
                if (host ==
                    null
                ) {
                    BindTo.Ephemeral
                } else {
                    BindTo.at(IpAddress(host), LocalPort.Ephemeral)
                },
                bufferFactory = factory,
            ).also { opened += it }

    private suspend fun resolve(
        host: String,
        port: Int,
    ): SocketAddress = resolved(Host(host), Port(port))

    private fun payload() = factory.allocate(4.bytes).also { it.writeInt(0x51554943) }.also { it.resetForRead() }

    /** The same IP, whether spelled IPv4 or as the IPv4-mapped IPv6 a dual-stack socket reports. */
    private suspend fun sameAddress(
        actual: SocketAddress,
        expected: String,
    ): Boolean = actual.canonical() == resolve(expected, ANY_PORT).canonical()

    private fun SocketAddress.canonical(): Pair<Long, Long> {
        val apple = this as AppleSocketAddress
        return when (apple.family) {
            IpFamily.V4 -> 0L to (0xFFFF_0000_0000L or apple.lo)
            IpFamily.V6 -> apple.hi to apple.lo
        }
    }

    /** The next datagram, or `null` after [window] — closing the socket to end the wait. */
    private suspend fun AnyPeerDatagramChannel.receiveWithin(window: Duration): CopiedDatagram? =
        coroutineScope {
            val pending = async(Dispatchers.Default) { receiveCopied() }
            val result = withTimeoutOrNull(window) { pending.await() }
            if (result == null) {
                close()
                (pending.await() as? CopiedReceive.Received)?.datagram?.payload?.freeNativeMemory()
                null
            } else {
                (result as? CopiedReceive.Received)?.datagram
            }
        }

    private companion object {
        /** A port for an address whose port nobody reads (a source address names only the IP to leave from): the first valid one. */
        const val ANY_PORT = 1

        val RECEIVE_WINDOW = 5.seconds
        val SILENCE_WINDOW = 300.milliseconds
    }
}
