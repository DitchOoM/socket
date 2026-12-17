@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Put
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A datagram in and a datagram out allocate nothing: a ping leaves one host, crosses the virtual network, is offered to the
 * other host's machine, answered, crosses back and is offered to the first machine, and a round of those allocates 0 bytes
 * on the thread. The network, both hosts, both inboxes and outboxes, the routing and the wake are all in the measurement; only
 * the machines' own work is trivial. Each round is measured alone and the smallest must be 0 B.
 */
class DatagramHostAllocationTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean

    /** Answers each 8-byte datagram with the same eight bytes, from the end it came to. */
    private class Echo : DatagramMachine {
        private val peers = Array(CAPACITY) { PeerKey.Unknown }
        private val ons = Array(CAPACITY) { PeerKey.Unknown }
        private val values = LongArray(CAPACITY)
        private var queued = 0
        var echoed = 0L

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: EcnMark,
            now: Nanos,
        ) {
            if (queued == CAPACITY) return
            values[queued] = payload.readLong()
            peers[queued] = from
            ons[queued] = on
            queued++
        }

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            for (i in 0 until queued) {
                out.buffer(ons[i]).writeLong(values[i])
                if (out.cut(peers[i]) == Put.Taken) echoed++
            }
            queued = 0
            return DatagramWake.Idle
        }

        private companion object {
            const val CAPACITY = 64
        }
    }

    /** Sends [burst] numbered datagrams to the echo each time it is asked, and counts what comes back. */
    private class Pinger(
        private val to: PeerKey,
        private val from: PeerKey,
        private val burst: Int,
    ) : DatagramMachine {
        var returned = 0L
        var sent = 0L
        var asked = false

        override fun onDatagram(
            from: PeerKey,
            on: PeerKey,
            payload: ReadBuffer,
            mark: EcnMark,
            now: Nanos,
        ) {
            if (payload.readLong() >= 0) returned++
        }

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal,
            now: Nanos,
        ) = Unit

        override fun onFlush(
            out: DatagramOutlet,
            now: Nanos,
        ): DatagramWake {
            if (asked) {
                asked = false
                for (i in 0 until burst) {
                    out.buffer(from).writeLong(sent)
                    if (out.cut(to) == Put.Taken) sent++
                }
            }
            return DatagramWake.Idle
        }
    }

    @Test
    fun aDatagramInAndOutOfAHostAllocatesNothing() {
        val a = PeerKey.v4(5000, 0x0A000001u)
        val b = PeerKey.v4(3478, 0x0A000009u)
        val net = VirtualDatagramNet(BufferFactory.Default, latencyNanos = 0L)
        val pinger = Pinger(b, a, BURST)
        val echo = Echo()
        val pingHost = DatagramHost(pinger, BufferFactory.Default)
        val echoHost = DatagramHost(echo, BufferFactory.Default)
        pingHost.add(a, net.link(a))
        echoHost.add(b, net.link(b))
        var now = 0L
        val perRound =
            minBytesPerRound {
                repeat(PINGS_PER_ROUND / BURST) {
                    now++
                    pinger.asked = true
                    pingHost.turn(Nanos(now))
                    echoHost.turn(Nanos(now))
                    pingHost.turn(Nanos(now))
                }
            }
        assertEquals(0L, perRound.min(), "bytes per round of $PINGS_PER_ROUND pings through two hosts and the network: $perRound")
        val expected = (WARM_UP + ROUNDS).toLong() * PINGS_PER_ROUND
        assertEquals(expected, pinger.sent, "every ping was sent")
        assertEquals(expected, pinger.returned, "and every echo came back")
        assertEquals(expected, echo.echoed)
        assertEquals(expected * 2, pingHost.datagramsOut + pingHost.datagramsIn)
    }

    private fun minBytesPerRound(round: () -> Unit): List<Long> {
        repeat(WARM_UP) { round() }
        val id = Thread.currentThread().threadId()
        return List(ROUNDS) {
            val before = threads.getThreadAllocatedBytes(id)
            round()
            threads.getThreadAllocatedBytes(id) - before
        }
    }

    private companion object {
        const val BURST = 8
        const val WARM_UP = 400
        const val ROUNDS = 8
        const val PINGS_PER_ROUND = 4_096
    }
}
