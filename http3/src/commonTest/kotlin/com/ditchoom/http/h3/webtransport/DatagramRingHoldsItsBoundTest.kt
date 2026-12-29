package com.ditchoom.http.h3.webtransport

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.h3.DatagramQueueBound
import com.ditchoom.http.h3.DatagramQueueBoundOf
import com.ditchoom.sansio.testkit.conformance.HeldMemory
import com.ditchoom.sansio.testkit.conformance.assertBoundIsHeld
import kotlin.test.Test
import kotlin.test.assertEquals

/** The bound counts what is really held ([assertBoundIsHeld]): a session's received datagrams that nobody reads. */
class DatagramRingHoldsItsBoundTest {
    @Test
    fun ofDatagramsNobodyReads() {
        val held = HeldMemory()
        val ring = SessionDatagramRing((DatagramQueueBound.of(DATAGRAMS) as DatagramQueueBoundOf.Made).bound, held)
        // Sizes that wander up to 1,200 B: a slot is the next power of two, and the old one goes once the larger is made.
        assertBoundIsHeld("a ring of $DATAGRAMS datagrams", held, bound = (DATAGRAMS * SLOT).bytes, beside = SLOT.bytes) {
            repeat(10_000) {
                val lent = BufferFactory.Default.allocate((1 + it * 7 % LARGEST).bytes)
                while (lent.hasRemaining()) lent.writeByte(1)
                lent.resetForRead()
                ring.offer(lent, SENDER)
                lent.freeIfNeeded()
            }
        }
        ring.close()
        assertEquals(0.bytes, held.now)
    }

    private companion object {
        const val DATAGRAMS = 32
        const val LARGEST = 1_200
        const val SLOT = 2_048
    }
}
