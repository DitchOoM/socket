@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.MiB
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Put
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.testshared.AllocationWindows
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A datagram in and a datagram out allocate nothing: a ping leaves one host, crosses the virtual network, is offered to the
 * other host's machine, answered, crosses back and is offered to the first machine, and a round of those allocates 0 bytes
 * on the thread. The network, both hosts, both inboxes and outboxes, the routing and the wake are all in the measurement; only
 * the machines' own work is trivial. Each round is measured alone and the smallest must be 0 B.
 */
class DatagramHostAllocationTest {
    /** Answers each 8-byte datagram with the same eight bytes, from the end it came to. */
    private class Echo : DatagramMachine {
        private val peers = Array(CAPACITY) { PeerKey.Unknown }
        private val ons = Array(CAPACITY) { PeerKey.Unknown }
        private val values = LongArray(CAPACITY)
        private var queued = 0
        var echoed = 0L

        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) {
            if (queued == CAPACITY) return
            values[queued] = d.payload.readLong()
            peers[queued] = d.from
            ons[queued] = d.on
            queued++
        }

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) = Unit

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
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
            d: Arrived,
            now: Nanos,
        ) {
            if (d.payload.readLong() >= 0) returned++
        }

        override fun onPeerRefused(
            peer: PeerKey,
            on: PeerKey,
            why: DatagramRefusal.PeerRefusal,
            now: Nanos,
        ) = Unit

        override fun onReady(
            peer: PeerKey,
            on: PeerKey,
            info: LinkInfo,
            now: Nanos,
        ) = Unit

        override fun onCut(
            from: PeerKey,
            on: PeerKey,
            now: Nanos,
        ) = Unit

        override fun onLinkLost(
            on: PeerKey,
            why: DatagramRefusal.LinkRefusal,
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
    fun aDatagramInAndOutOfAHostAllocatesNothing() = pingsThrough(Watch.Off, Watch.Off)

    /**
     * A host that is watched, at a level nothing on a clean pass reaches (Warning), adds nothing either: the Debug facts of a batch
     * are one check each and are never built, and the counting is plain numbers. This is the layer's "off costs 0 B per pass".
     */
    @Test
    fun aWatchedHostAtWarningAllocatesNothingOnACleanPass() {
        val recorder = Recorder(1.MiB, WhenFull.DropOldest)
        val clock =
            object : Clock {
                override fun now(): Nanos = Nanos(1L)

                override suspend fun sleepUntil(time: Nanos) = Unit
            }

        fun watch() =
            Watch.of(listOf(Observation.Kept(DatagramLayer.Warning, recorder)), DrainStart { error("nothing is delivered live") }, clock)
        pingsThrough(watch(), watch())
        assertEquals(0, recorder.recording().all.size, "a clean pass tells nothing at Warning")
    }

    private fun pingsThrough(
        pingWatch: Watch,
        echoWatch: Watch,
    ) {
        val a = PeerKey.v4(5000, 0x0A000001u)
        val b = PeerKey.v4(3478, 0x0A000009u)
        val net = VirtualDatagramNet(BufferFactory.Default, latencyNanos = 0L)
        val pinger = Pinger(b, a, BURST)
        val echo = Echo()
        val pingHost = DatagramHost(pinger, BufferFactory.Default, HostOptions.Default.withWatch(pingWatch))
        val echoHost = DatagramHost(echo, BufferFactory.Default, HostOptions.Default.withWatch(echoWatch))
        pingHost.add(a, net.link(a))
        echoHost.add(b, net.link(b))
        var now = 0L
        val round = {
            repeat(PINGS_PER_ROUND / BURST) {
                now++
                pinger.asked = true
                pingHost.turn(Nanos(now))
                echoHost.turn(Nanos(now))
                pingHost.turn(Nanos(now))
            }
        }
        repeat(WARM_UP) { round() }
        val smallest = AllocationWindows.smallestOf { round() }
        assertEquals(0L, smallest, "bytes in the smallest window of $PINGS_PER_ROUND pings through two hosts and the network")
        val expected = (WARM_UP + AllocationWindows.WINDOWS).toLong() * PINGS_PER_ROUND
        assertEquals(expected, pinger.sent, "every ping was sent")
        assertEquals(expected, pinger.returned, "and every echo came back")
        assertEquals(expected, echo.echoed)
        assertEquals(expected * 2, pingHost.datagramsOut + pingHost.datagramsIn)
    }

    private companion object {
        const val BURST = 8
        const val WARM_UP = 400
        const val PINGS_PER_ROUND = 4_096
    }
}
