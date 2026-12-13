package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.testkit.fault.FaultSchedule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** What the shared hostile link does to a datagram, with no connection on it: each impairment alone, on a clock the test moves. */
class FakeDatagramLinkTests {
    private var now = 0L
    private val client = PathKey(4, 5000, 0L, 0x7F000001L)

    private fun link(seed: Long = 1L) = FakeDatagramLink({ now }, seed)

    /** Sends [count] one-byte datagrams numbered from 0 from [from], through the link's admit and carry. */
    private fun FakeDatagramLink.sendNumbered(
        count: Int,
        from: End = End.Client,
        size: Int = 1,
        first: Int = 0,
    ) {
        repeat(count) { n ->
            if (admit(from, size)) carry(from, ByteArray(size) { (first + n).toByte() }, client.port, client)
        }
    }

    /** What arrived by [at], in the order it arrived, as the numbers it carried. */
    private fun FakeDatagramLink.arrivedBy(at: Long): List<Int> {
        val out = ArrayList<Int>()
        while (true) out += (takeDue(at) ?: break).bytes[0].toInt()
        return out
    }

    @Test
    fun aDatagramArrivesAfterTheOneWayDelayAndNotBefore() {
        val link = link()
        link.oneWay = 30.milliseconds
        link.sendNumbered(1)
        assertEquals(30_000_000L, link.nextArrival())
        assertNull(link.takeDue(29_999_999L))
        assertEquals(listOf(0), link.arrivedBy(30_000_000L))
        assertEquals(Long.MAX_VALUE, link.nextArrival())
    }

    @Test
    fun theDelayEachWayIsItsOwn() {
        val link = link()
        link.oneWay(End.Server, 10.milliseconds)
        link.oneWay(End.Client, 50.milliseconds)
        link.sendNumbered(1, from = End.Client)
        link.sendNumbered(1, from = End.Server)
        assertEquals(10_000_000L, link.nextArrival())
        assertEquals(listOf(0), link.arrivedBy(10_000_000L))
        assertEquals(listOf(0), link.arrivedBy(50_000_000L))
    }

    @Test
    fun scriptedLossTakesExactlyTheDatagramsNamed() {
        val link = link()
        link.impair(End.Server) {
            drop(nth = 1)
            drop(nth = 3)
        }
        link.sendNumbered(5)
        assertEquals(listOf(0, 2, 4), link.arrivedBy(0))
        assertEquals(2L, link.counts.lost)
        link.dropNext(End.Client, 2)
        link.sendNumbered(4)
        assertEquals(listOf(2, 3), link.arrivedBy(0))
    }

    @Test
    fun randomLossComesInBurstsAndReplaysFromItsSeed() {
        fun fates(seed: Long): List<Boolean> {
            val link = link(seed)
            link.impair(End.Server) { dropBurst(0.2, 3) }
            return List(500) { link.admit(End.Client, 1) }
        }
        val first = fates(7)
        assertEquals(first, fates(7), "a seed replays to the same fates")
        assertTrue(first != fates(8), "another seed draws others")
        // Every loss takes three in a row, but for one at the end of the run.
        var run = 0
        val runs = ArrayList<Int>()
        for (carried in first) {
            if (!carried) {
                run++
            } else if (run > 0) {
                runs.add(run).also { run = 0 }
            }
        }
        assertTrue(runs.isNotEmpty() && runs.all { it % 3 == 0 }, "bursts of three: $runs")
        val rate = first.count { !it } / 500.0
        assertTrue(rate in 0.3..0.9, "a fifth of the datagrams start a burst of three, which is most of them: $rate")
    }

    @Test
    fun jitterAloneReordersWhatWasSentInOrder() {
        val link = link(3)
        link.oneWay(End.Server, 10.milliseconds)
        link.impair(End.Server) { delay(0.milliseconds, jitter = 40.milliseconds) }
        link.sendNumbered(64)
        val arrived = link.arrivedBy(60_000_000L)
        assertEquals(64, arrived.size, "nothing is lost")
        assertEquals((0 until 64).toSet(), arrived.toSet())
        assertTrue(arrived != arrived.sorted(), "jitter of four times the spacing reorders")
    }

    @Test
    fun aReorderedDatagramIsPassedByTheOnesAfterIt() {
        val link = link(5)
        link.oneWay(End.Server, 10.milliseconds)
        link.impair(End.Server) { delay(probability = 1.0, by = 25.milliseconds) }
        link.sendNumbered(1, first = 0)
        link.impair(End.Server, FaultSchedule.CLEAN)
        now += 1_000_000L
        link.sendNumbered(1, first = 1)
        assertEquals(listOf(1, 0), link.arrivedBy(40_000_000L), "the second, sent later, arrives first")
        assertEquals(1L, link.counts.reordered)
    }

    @Test
    fun aDuplicatedDatagramArrivesTwiceTheSecondAfterItsGap() {
        val link = link()
        link.oneWay(End.Server, 5.milliseconds)
        link.impair(End.Server) { duplicate(probability = 1.0, spacing = 2.milliseconds) }
        link.sendNumbered(1)
        assertEquals(listOf(0), link.arrivedBy(5_000_000L))
        assertEquals(emptyList(), link.arrivedBy(6_999_999L))
        assertEquals(listOf(0), link.arrivedBy(7_000_000L))
        assertEquals(1L, link.counts.duplicated)
    }

    @Test
    fun aDatagramOverTheMtuIsLostAndAChangeOfMtuHoldsFromThenOn() {
        val link = link()
        link.mtu = 1200
        link.sendNumbered(1, size = 1200)
        link.sendNumbered(1, size = 1201)
        assertEquals(1L, link.counts.lostToMtu)
        link.mtu = 800
        link.sendNumbered(1, size = 1200)
        link.sendNumbered(1, size = 800)
        assertEquals(2, link.arrivedBy(0).size, "the first 1200 and the 800 got through; the rest is lost")
        assertEquals(2L, link.counts.lostToMtu)
    }

    @Test
    fun aRebindingChangesTheSourceTheOtherEndSeesFromThenOn() {
        val link = link()
        link.sendNumbered(1)
        val moved = PathKey(4, 6000, 0L, 0x7F000001L)
        link.rebind(End.Client, moved)
        link.sendNumbered(1)
        link.unbind(End.Client)
        link.sendNumbered(1)
        val sources = generateSequence { link.takeDue(0) }.map { it.source }.toList()
        assertEquals(listOf(client, moved, client), sources)
    }

    @Test
    fun whatAHeldEndSendsLeavesTogetherOnRelease() {
        val link = link()
        link.oneWay = 20.milliseconds
        link.hold(End.Client)
        link.sendNumbered(3)
        assertEquals(3, link.heldFrom(End.Client))
        assertEquals(Long.MAX_VALUE, link.nextArrival())
        now = 100_000_000L
        link.release(End.Client)
        assertFalse(link.heldFrom(End.Client) > 0)
        assertEquals(120_000_000L, link.nextArrival())
        assertEquals(listOf(0, 1, 2), link.arrivedBy(120_000_000L))
    }

    @Test
    fun theDatagramsInFlightFromOneEndAreLostWithoutTouchingTheOthers() {
        val link = link()
        link.oneWay = 10.milliseconds
        link.sendNumbered(3, from = End.Client)
        link.sendNumbered(2, from = End.Server)
        assertEquals(3, link.loseInFlight(End.Client))
        assertEquals(0, link.inFlightToward(End.Server))
        assertEquals(2, link.inFlightToward(End.Client))
    }
}

/** The link's fault vocabulary is the testkit's: corruption, which the old link had no word for, and a blackhole. */
class FakeDatagramLinkFaultTests {
    private var now = 0L
    private val client = PathKey(4, 5000, 0L, 0x7F000001L)

    @Test
    fun aCorruptedDatagramArrivesWithTheByteFlippedAndTheOriginalIsUntouched() {
        val link = FakeDatagramLink({ now })
        link.impair(End.Server) {
            corrupt(nth = 1, offset = 2, flipMask = 0x0F)
        }
        val sent = ByteArray(4) { 0x10 }
        repeat(3) {
            assertTrue(link.admit(End.Client, sent.size))
            link.carry(End.Client, sent, client.port, client)
        }
        val arrived = generateSequence { link.takeDue(0) }.map { it.bytes.toList() }.toList()
        assertEquals(
            listOf(listOf(0x10, 0x10, 0x10, 0x10), listOf(0x10, 0x10, 0x1F, 0x10), listOf(0x10, 0x10, 0x10, 0x10)),
            arrived.map { b ->
                b.map { it.toInt() }
            },
        )
        assertEquals(1L, link.counts.corrupted)
        assertEquals(listOf<Byte>(0x10, 0x10, 0x10, 0x10), sent.toList(), "the sender's array is never edited")
    }

    @Test
    fun aBlackholeTakesEveryDatagramFromTheOneNamed() {
        val link = FakeDatagramLink({ now })
        link.impair(End.Server) { blackholeFrom(2) }
        val carried = List(5) { link.admit(End.Client, 1) }
        assertEquals(listOf(true, true, false, false, false), carried)
    }
}
