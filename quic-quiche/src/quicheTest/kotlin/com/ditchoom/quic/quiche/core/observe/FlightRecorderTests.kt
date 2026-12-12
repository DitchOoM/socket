package com.ditchoom.quic.quiche.core.observe

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

/** The flight ring: preallocated records that keep the newest and count what they lost. */
class FlightRecorderTests {
    @Test
    fun aFullRingKeepsTheNewestRecordsAndCountsWhatItLost() {
        val ring = FlightRing(4)
        repeat(10) { ring.timer(FlightKind.TimerArm, it * 10L, dueNanos = it + 1L) }

        assertEquals(4, ring.size)
        assertEquals(6L, ring.dropped)
        assertEquals(60L, ring.nanosAt(0))
        assertEquals(90L, ring.nanosAt(3))
        assertEquals(7L, ring.aAt(0))
    }

    @Test
    fun anAddressIsRecordedOnceAndKeepsItsId() {
        val ring = FlightRing(4)
        val first = ring.bindAddress(4, 1, 0L, 2L)
        val other = ring.bindAddress(4, 1, 0L, 3L)
        assertNotEquals(first, other)
        assertEquals(first, ring.bindAddress(4, 1, 0L, 2L))
        assertEquals(2, ring.addressCount)
    }

    @Test
    fun aDatagramRecordKeepsItsFields() {
        val ring = FlightRing(2)
        val peer = ring.bindAddress(4, 443, 0L, 1L)
        ring.datagram(FlightKind.DatagramIn, 5L, 1200, 0, peer, tag = 77L, head = 88L)
        assertEquals(FlightKind.DatagramIn, ring.kindAt(0))
        assertEquals(1200, ring.lengthAt(0))
        assertEquals(peer, ring.peerAt(0))
        assertEquals(77L, ring.aAt(0))
        assertEquals(88L, ring.bAt(0))
    }

    @Test
    fun aRingThatGrowsHoldsWhatAWholeRingWould() {
        // Capacities around every doubling of the head and past the first wrap; the reference is a ring that never grows (capacity within the head).
        for (capacity in listOf(65, 100, 128, 129, 1000, 2048)) {
            val ring = FlightRing(capacity)
            val total = capacity * 2 + 7
            repeat(
                total,
            ) { n ->
                ring.put(
                    FlightKind.TimerArm,
                    n * 3L,
                    n and 0xFF,
                    n and 0xFFFF,
                    (n * 7) and 0xFFFF,
                    n and 0xFFFF,
                    n + 1L,
                    -n.toLong(),
                )
            }
            assertEquals(capacity, ring.size)
            assertEquals((total - capacity).toLong(), ring.dropped)
            for (i in 0 until capacity) {
                val n = total - capacity + i
                assertEquals(n * 3L, ring.nanosAt(i), "capacity $capacity record $i")
                assertEquals(n and 0xFF, ring.subAt(i))
                assertEquals(n and 0xFFFF, ring.localAt(i))
                assertEquals((n * 7) and 0xFFFF, ring.peerAt(i))
                assertEquals(n + 1L, ring.aAt(i))
                assertEquals(-n.toLong(), ring.bAt(i))
            }
        }
    }

    @Test
    fun aRingStillGrowingReadsFromItsOldestRecord() {
        val ring = FlightRing(1000)
        for (n in 0 until 300) {
            ring.timer(FlightKind.TimerArm, n.toLong(), dueNanos = n + 1L)
            assertEquals(n + 1, ring.size)
            assertEquals(0L, ring.nanosAt(0))
            assertEquals(n.toLong(), ring.nanosAt(n))
        }
    }

    @Test
    fun theAddressTableGrowsToItsLimitThenReusesItsOldestId() {
        val ring = FlightRing(4)
        val ids = (0 until FlightRing.MAX_ADDRESSES).map { ring.bindAddress(4, it, 0L, it.toLong()) }
        assertEquals((0 until FlightRing.MAX_ADDRESSES).toList(), ids)
        for (id in ids) {
            assertEquals(id, ring.portOf(id))
            assertEquals(id.toLong(), ring.loOf(id))
            assertEquals(id, ring.bindAddress(4, id, 0L, id.toLong()))
        }
        assertEquals(0, ring.bindAddress(6, 9, 1L, 1L), "a full table reuses its oldest id")
        assertEquals(9, ring.portOf(0))
        assertEquals(FlightRing.MAX_ADDRESSES, ring.addressCount)
    }
}
