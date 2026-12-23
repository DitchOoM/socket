@file:OptIn(InternalIoApi::class, ExperimentalSansIoApi::class)

package com.ditchoom.io.datagram

import com.ditchoom.buffer.MiB
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.LateLoop
import com.ditchoom.io.LateLoopSink
import com.ditchoom.io.LateLoops
import com.ditchoom.io.LoopWaitedOn
import com.ditchoom.io.testkit.datagram.VirtualDatagramNet
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Level
import com.ditchoom.sansio.LinkInfo
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import com.ditchoom.sansio.Where
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private const val SECOND = 1_000_000_000L

/**
 * A datagram host that is turned seconds after the time its machine asked for tells so: a [DatagramLoopLate] to every live link and
 * one report to [LateLoops], by the clock the driver turns it by. Turns on time, or early on input, tell nothing.
 */
class DatagramLateTests {
    private val memory = TestMemory()
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)
    private val heard = ArrayList<LateLoop>()
    private var before = LateLoopSink.None
    private val a = PeerKey.v4(5000, 0x0A000001u)
    private val b = PeerKey.v4(5001, 0x0A000001u)

    @BeforeTest
    fun listen() {
        before = LateLoops.listen { heard += it }
    }

    @AfterTest
    fun giveBack() {
        LateLoops.listen(before)
        memory.releaseAll()
    }

    private val clock =
        object : Clock {
            var reads = 0L

            override fun now(): Nanos = Nanos(++reads)

            override suspend fun sleepUntil(time: Nanos) = Unit
        }

    /** Asks to be turned again [after] nanoseconds from every flush. */
    private class Waiting(
        val after: Long,
    ) : DatagramMachine {
        override fun onDatagram(
            d: Arrived,
            now: Nanos,
        ) = Unit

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
        ): DatagramWake = DatagramWake.at(Nanos(now.raw + after))
    }

    private fun host(): Pair<DatagramHost, List<Where.Link>> {
        val net = VirtualDatagramNet(memory, latencyNanos = 0L)
        val watch =
            Watch.of(
                listOf(Observation.Kept(DatagramLayer.Warning, recorder)),
                DrainStart { error("nothing is delivered live") },
                clock,
            )
        val host = DatagramHost(Waiting(SECOND), memory, HostOptions.Default.withWatch(watch))
        val names = listOf(Where.Link("udp#1"), Where.Link("udp#2"))
        host.add(a, net.link(a), names[0])
        host.add(b, net.link(b), names[1])
        return host to names
    }

    @Test
    fun aTurnFiveSecondsAfterTheTimeItAskedForIsToldToEveryLiveLinkAndReportedOnce() {
        val (host, names) = host()
        // The first turn asks for the next at 1 s; the driver comes at 6 s.
        host.turn(Nanos(0))
        host.turn(Nanos(6 * SECOND))
        val facts =
            recorder
                .recording()
                .of(DatagramLayer)
                .map { it.fact }
                .filterIsInstance<DatagramLoopLate>()
        assertEquals(names, facts.map { it.at }, "every live link is told, once")
        val fact = facts.first()
        assertEquals(5.seconds, fact.late)
        assertEquals(1.seconds, fact.bound)
        assertEquals(LoopWaitedOn.Deadline, fact.waitedOn)
        assertEquals(Level.Warning, fact.level)
        assertTrue(fact.pass is com.ditchoom.sansio.Pass.On, "the fact says which pass")
        assertEquals(1, heard.size)
        assertEquals(LoopWaitedOn.Deadline, heard.single().waitedOn)
        assertEquals(2L, heard.single().passes, "the pass count is the host's own turns")
        host.close(Nanos(7 * SECOND))
    }

    @Test
    fun turnsOnTimeOrEarlyOrJustInsideTheBoundTellNothing() {
        val (host, _) = host()
        host.turn(Nanos(0))
        // Early (input arrived), on time, and 900 ms late each ask for the next turn a second on.
        host.turn(Nanos(SECOND / 2))
        host.turn(Nanos(SECOND / 2 + SECOND))
        host.turn(Nanos(SECOND / 2 + 2 * SECOND + 900_000_000L))
        assertTrue(
            recorder
                .recording()
                .of(DatagramLayer)
                .map { it.fact }
                .none { it is DatagramLoopLate },
        )
        assertTrue(heard.isEmpty(), "nothing is reported: $heard")
        assertIs<DatagramHost>(host)
        host.close(Nanos(10 * SECOND))
    }
}
