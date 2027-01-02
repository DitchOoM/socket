@file:OptIn(ExperimentalDatagramApi::class, InternalIoApi::class)

package com.ditchoom.udp

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.datagram.DatagramHandler
import com.ditchoom.io.datagram.DatagramLender
import com.ditchoom.io.datagram.DatagramReceipt
import com.ditchoom.io.datagram.Ecn
import com.ditchoom.io.datagram.HopLimit
import com.ditchoom.io.datagram.LocalAddress
import com.ditchoom.io.datagram.receive
import com.ditchoom.outcome.getOrElse
import com.ditchoom.testkit.udp.Rfc9443Claims
import com.ditchoom.testshared.AllocationWindows
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.datagram.close
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.atomics.AtomicLong
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The runtime witness for the shared port's promise: routing a datagram (first-byte table, the source test where two claims
 * share a byte, the copy into the handle's preallocated slot, the wake check) allocates nothing per datagram. Held to exact zero
 * over the smallest of [AllocationWindows.WINDOWS] windows of 60 datagrams (a handle's ring holds 64), against the >= 16 bytes
 * per datagram that a per-datagram view, queue node or boxed address would cost.
 *
 * The four datagrams cycle over every kind of route: a plain claim (STUN), a byte two claims share, taken by QUIC (a sender that
 * is not a relay), the same byte taken by TURN (a relay), and a byte no claim covers, dropped and then delivered to a handler.
 */
@OptIn(ExperimentalAtomicApi::class)
class SharedPortAllocationTest {
    private val peer = SocketAddress(IpAddress("192.0.2.20"), Port(51234))
    private val relay = SocketAddress(IpAddress("192.0.2.10"), Port(3478))

    private fun datagram(firstByte: Int): PlatformBuffer =
        BufferFactory.Default.allocate(64.bytes).apply {
            repeat(64) { writeByte(if (it == 0) firstByte.toByte() else it.toByte()) }
            resetForRead()
        }

    private val quicBesideTurn =
        ChannelClaim(
            "QUIC",
            listOf(
                Cover((FirstBytes.of(80, 127) as FirstBytes.Made.Ok).bytes + (FirstBytes.of(192, 255) as FirstBytes.Made.Ok).bytes),
                Cover((FirstBytes.of(64, 79) as FirstBytes.Made.Ok).bytes, ClaimSources.AnyExcept(setOf(relay))),
            ),
        )

    private fun route(policy: Unclaimed): Long =
        runBlocking {
            val channel = UdpSocket.bind(BindTo.at(IpAddress("127.0.0.1"), LocalPort.Ephemeral))
            val shared =
                channel
                    .share(this) {
                        val stun = claim(Rfc9443Claims.Stun)
                        val quic = claim(quicBesideTurn)
                        val turn = claim(Rfc9443Claims.turnChannel(setOf(relay)))
                        unclaimed(policy)
                        Triple(stun, quic, turn)
                    }.getOrElse { throw AssertionError("refused: $it") }
            val (stun, quic, turn) = shared.handles
            val datagrams = listOf(datagram(0x00), datagram(0x40), datagram(0x40), datagram(0x08))
            val senders = listOf(peer, peer, relay, peer)
            val lender = DatagramLender()
            val handler = DatagramHandler { shared.router.route(it) }
            val taken = AtomicLong(0)

            fun window(into: AllocationWindows.Tally) =
                into.window {
                    for (i in 0 until PER_WINDOW) {
                        val k = i % datagrams.size
                        lender.lend(datagrams[k], senders[k], Ecn.Unknown, LocalAddress.Unknown, HopLimit.Unknown, handler)
                    }
                }

            // Each window routes 15 datagrams to each of the three handles (and 15 to nobody): a receive of those answers at once.
            suspend fun drain() {
                for (handle in listOf(stun, quic, turn)) {
                    repeat(PER_WINDOW / 4) {
                        if (handle.receive { 1 } is DatagramReceipt.Received) taken.incrementAndFetch()
                    }
                }
            }
            // Warm up: class loading and the first compiles are not a datagram's cost.
            val warmUp = AllocationWindows.Tally()
            repeat(80) {
                window(warmUp)
                drain()
            }
            val windows = AllocationWindows.Tally()
            repeat(AllocationWindows.WINDOWS) {
                window(windows)
                drain()
            }
            val smallest = windows.smallest
            println(
                "[shared port routing allocation, unclaimed=${policy::class.simpleName}] $smallest B over $PER_WINDOW datagrams, taken=${taken.load()}",
            )
            assertTrue(taken.load() > 0, "no datagram reached a handle")
            shared.close()
            smallest
        }

    @Test
    fun routingADatagramAllocatesNothingWhenUnclaimedAreDropped() {
        assertEquals(0L, route(Unclaimed.Drop), "routing must not allocate per datagram")
    }

    @Test
    fun routingADatagramAllocatesNothingWhenUnclaimedAreDelivered() {
        val seen = AtomicLong(0)
        assertEquals(0L, route(Unclaimed.Deliver { seen.incrementAndFetch() }), "routing must not allocate per datagram")
    }
}

private const val PER_WINDOW = 60
