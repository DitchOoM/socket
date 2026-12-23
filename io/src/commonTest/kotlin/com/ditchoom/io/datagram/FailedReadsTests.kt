@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class, InternalLinkLoopApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.testkit.datagram.VirtualDatagramLink
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.nanoseconds

/** A link whose reads fail while its socket does not say that it is closed: read less and less often, never given up, and off its poller meanwhile. */
class FailedReadsTests {
    private val memory = TestMemory()
    private val net = VirtualDatagramNet(memory)
    private val local = PeerKey.v4(5000, 0x0A000101u)
    private val peer = PeerKey.v4(5001, 0x0A000102u)
    private val link = net.link(local)
    private val seated = ArrayList<String>()
    private val machine =
        object : Recording() {
            val heard = ArrayList<Duration>()

            override fun onDatagram(
                d: Arrived,
                now: Nanos,
            ) {
                heard += now.raw.nanoseconds
            }

            override fun onFlush(
                out: DatagramOutlet,
                now: Nanos,
            ): DatagramWake = DatagramWake.Idle
        }
    private val hostMemory = HostMemory(memory)
    private val host =
        DatagramHost
            .onLoop(
                machine,
                memory,
                HostOptions.Default,
                object : LinkSeats by LinkSeats.Nobody {
                    override fun rest(link: DatagramLink) {
                        seated += "rest"
                    }

                    override fun readAgain(link: DatagramLink) {
                        seated += "read again"
                    }
                },
                hostMemory,
            ).also { it.add(local, link) }

    @AfterTest
    fun giveBack() {
        host.close(net.now)
        hostMemory.free()
        net.close()
        memory.releaseAll()
    }

    /** Turns the host whenever it asks to be turned, up to [end]: when it read the link. */
    private fun readsUntil(end: Duration): List<Duration> {
        val reads = ArrayList<Duration>()
        while (true) {
            val before = link.readCount
            val wake = host.turn(net.now)
            if (link.readCount > before) reads += net.now.raw.nanoseconds
            val next = wake.fold({ Long.MAX_VALUE }, { it.raw })
            if (next > end.inWholeNanoseconds) return reads
            net.advanceTo(Nanos(next))
        }
    }

    @Test
    fun aLinkThatFailsEachReadIsReadLessAndLessOften() {
        link.reads = VirtualDatagramLink.Reads.Fail(DatagramRefusal.LinkRefusal.Broken.Unnamed)
        assertEquals(listOf(0, 10, 30, 70, 150, 310, 630, 1270, 2270, 3270).map { it.milliseconds }, readsUntil(4000.milliseconds))
        assertEquals(emptyList(), machine.lost.toList())
        assertEquals("rest", seated.last(), "its poller does not watch it")
    }

    @Test
    fun whatArrivedMeanwhileIsHeardAndTheNextFailureStartsWithTheShortestPause() {
        val other = net.link(peer)
        val sender = DatagramOutbox(other, memory, 1, 100)
        sender.buffer(PeerKey.Unknown).writeByte(1)
        sender.cut(local)
        other.send(sender)
        sender.free()
        link.reads = VirtualDatagramLink.Reads.Fail(DatagramRefusal.LinkRefusal.Broken.Io)
        readsUntil(69.milliseconds)
        link.reads = VirtualDatagramLink.Reads.Deliver
        readsUntil(100.milliseconds)
        assertEquals(listOf(70.milliseconds), machine.heard)
        assertEquals("read again", seated.last())
        net.advanceTo(Nanos(200.milliseconds.inWholeNanoseconds))
        link.reads = VirtualDatagramLink.Reads.Fail(DatagramRefusal.LinkRefusal.Broken.Io)
        assertEquals(listOf(200, 210).map { it.milliseconds }, readsUntil(229.milliseconds))
    }
}
