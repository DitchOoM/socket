package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.quic.ReadAtLeast
import java.lang.reflect.Modifier
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A parked read's [ReadHold.Waiting] is made once per read that waits, so its size is pinned: with compressed
 * references, a 12-byte header, the continuation, the bound, the op id, the read's want, its epoch, the cell it withdraws from
 * and the watch of its caller's job fill 48 bytes. The read is its watch's completion handler, which costs 8 bytes more in the read
 * and saves the 24-byte lambda a read used to make for the watch.
 */
class ReadHoldLayoutTests {
    @Test
    fun aParkedReadsHoldIsFortyEightBytes() {
        assertEquals(WAITING_BYTES, shallowSize(ReadHold.Waiting::class.java))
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

    private fun shallowSize(type: Class<*>): Long {
        val unsafe = UNSAFE_CLASS.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        val offsetOf = UNSAFE_CLASS.getMethod("objectFieldOffset", java.lang.reflect.Field::class.java)
        var end = HEADER
        var at: Class<*>? = type
        while (at != null) {
            for (field in at.declaredFields) {
                if (Modifier.isStatic(field.modifiers)) continue
                val offset = offsetOf.invoke(unsafe, field) as Long
                end = maxOf(end, offset + widthOf(field.type))
            }
            at = at.superclass
        }
        return (end + ALIGN - 1) / ALIGN * ALIGN
    }

    private fun widthOf(type: Class<*>): Long =
        when (type) {
            java.lang.Long.TYPE, java.lang.Double.TYPE -> 8
            java.lang.Integer.TYPE, java.lang.Float.TYPE -> 4
            java.lang.Short.TYPE, java.lang.Character.TYPE -> 2
            java.lang.Byte.TYPE, java.lang.Boolean.TYPE -> 1
            else -> REFERENCE
        }

    private companion object {
        val UNSAFE_CLASS: Class<*> = Class.forName("sun.misc.Unsafe")
        const val HEADER = 12L
        const val REFERENCE = 4L
        const val ALIGN = 8L
        const val WAITING_BYTES = 48L
    }
}
