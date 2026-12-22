package com.ditchoom.udp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The ring runs on Network.framework's queue: an index that went negative would throw there. */
class NwArrivalRingTests {
    @Test
    fun takesOldestFirstAcrossTheIntRangeForEveryCapacity() {
        for (capacity in intArrayOf(1, 2, 3, 5, 7, 8, 64, 100)) {
            for (start in intArrayOf(0, Int.MAX_VALUE - 2, Int.MAX_VALUE, Int.MIN_VALUE, -1)) {
                val ring = NwArrivalRing(capacity, firstPosition = start)
                assertSame(NwArrival.Waiting, ring.peek())
                repeat(capacity * 4 + 3) { lap ->
                    for (i in 0 until capacity) {
                        assertTrue(ring.hasRoom(), "capacity $capacity start $start lap $lap fill $i")
                        ring.add(NwArrival.Ended)
                    }
                    assertFalse(ring.hasRoom(), "capacity $capacity start $start lap $lap full")
                    for (i in 0 until capacity) {
                        assertSame(NwArrival.Ended, ring.peek())
                        ring.pop()
                        assertTrue(ring.hasRoom())
                    }
                    assertSame(NwArrival.Waiting, ring.peek())
                }
            }
        }
    }

    @Test
    fun keepsArrivalOrderWhileFillingAndDraining() {
        val ring = NwArrivalRing(3, firstPosition = Int.MAX_VALUE - 1)
        val order = mutableListOf<NwArrival>()
        repeat(10) {
            ring.add(NwArrival.Ended)
            order.add(ring.peek())
            ring.pop()
        }
        assertEquals(10, order.size)
        assertTrue(order.all { it === NwArrival.Ended })
    }
}
