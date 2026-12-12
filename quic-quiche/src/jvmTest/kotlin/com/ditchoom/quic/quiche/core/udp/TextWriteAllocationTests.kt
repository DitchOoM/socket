package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeString
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Text written through a [ChainWriter] across a link boundary, and through a [PastEndWriter] past its room, is encoded
 * a byte at a time by the buffer library's fallback, with no staging buffer: the least of [ROUNDS] rounds is pinned at
 * 0 B.
 */
class TextWriteAllocationTests {
    @Test
    fun textAcrossALinkBoundaryAllocatesNothing() {
        val open = BufferFactory.Default.allocate(ROOM.bytes)
        val pool = Array(POOL) { BufferFactory.Default.allocate(LINK.bytes) }
        var next = 0
        val writer = ChainWriter(ROOM, { pool[next++ % POOL] }, {})
        val written =
            measured("chain writer text across links") {
                writer.begun().links.beginIn(open, 0, FIRST, FIRST)
                writer.writeString(TEXT)
                val needed = writer.needed()
                writer.links.handedOn()
                needed
            }
        assertEquals(TEXT.length, written)
    }

    @Test
    fun textPastTheRoomAllocatesNothing() {
        val into = BufferFactory.Default.allocate(ROOM.bytes)
        val writer = PastEndWriter(into, ROOM_PAST)
        val written =
            measured("past-end writer text past the room") {
                writer.restart(ROOM_PAST)
                writer.writeString(TEXT)
                writer.needed()
            }
        assertEquals(TEXT.length, written)
    }

    private fun measured(
        label: String,
        one: () -> Int,
    ): Int {
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val self = Thread.currentThread().id // the JDK 17 lane has no threadId()
        var last = 0
        repeat(WARM_UP) { last = one() }
        val rounds =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(self)
                repeat(PER_ROUND) { last = one() }
                threads.getThreadAllocatedBytes(self) - before
            }
        println("[$label] $PER_ROUND texts of ${TEXT.length} B: ${rounds.joinToString()} B")
        assertEquals(0L, rounds.min(), "rounds ${rounds.joinToString()} B")
        return last
    }

    private companion object {
        const val TEXT = "a text long enough to straddle several links of a stream value, ending here."
        const val ROOM = 4096
        const val ROOM_PAST = 8
        const val FIRST = 5
        const val LINK = 16
        const val POOL = 64
        const val WARM_UP = 50_000
        const val ROUNDS = 8
        const val PER_ROUND = 1_000
    }
}
