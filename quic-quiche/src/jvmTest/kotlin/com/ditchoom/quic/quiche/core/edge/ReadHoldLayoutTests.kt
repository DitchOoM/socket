package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.ReadAtLeast
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A parked read's [ReadHold.Waiting] is made once per read that waits, so its size is pinned: with compressed
 * references, a 12-byte header, the continuation, the bound, the op id, the read's want, the cell it withdraws from and the
 * watch of its caller's job fill 40 bytes.
 */
class ReadHoldLayoutTests {
    @Test
    fun aParkedReadsHoldIsFortyBytes() {
        assertEquals(WAITING_BYTES, shallowSize(PlainWaiting::class.java))
    }

    @Test
    fun aWantKeepsItsNeedAndUnreadAtEveryBound() {
        for (unread in Unread.entries) {
            for (bytes in intArrayOf(1, 2, ReadAtLeast.MAX_BYTES.toIntClamped() - 1, ReadAtLeast.MAX_BYTES.toIntClamped())) {
                val want = ReadWant.of(ReadAtLeast.of(bytes.bytes), unread)
                assertEquals(bytes, want.need)
                assertEquals(unread, want.unread)
            }
        }
    }

    private companion object {
        const val WAITING_BYTES = 40L
    }
}
