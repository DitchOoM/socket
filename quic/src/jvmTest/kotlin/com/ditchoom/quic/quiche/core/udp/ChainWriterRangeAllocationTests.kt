package com.ditchoom.quic.quiche.core.udp

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A range of native memory copied into a stream value's writer costs no view of it: the least of [ROUNDS] rounds is
 * pinned at 0 B.
 */
class ChainWriterRangeAllocationTests {
    @Test
    fun aRangeCopiedFromNativeMemoryAllocatesNothing() {
        val open = BufferFactory.Default.allocate(ROOM.bytes)
        val writer = ChainWriter(ROOM, { BufferFactory.Default.allocate(it.bytes) }, {})
        val source = sourceOf(BufferFactory.Default)
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val self = Thread.currentThread().id // the JDK 17 lane has no threadId()
        repeat(WARM_UP) { copied(writer, open, source) }
        val rounds =
            LongArray(ROUNDS) {
                val before = threads.getThreadAllocatedBytes(self)
                repeat(PER_ROUND) { copied(writer, open, source) }
                threads.getThreadAllocatedBytes(self) - before
            }
        println("[chain writer range allocation] $PER_ROUND ranges of $LENGTH B: ${rounds.joinToString()} B")
        assertEquals(0L, rounds.min(), "rounds ${rounds.joinToString()} B")
    }

    /** One range written into the room of [open], a single link. */
    private fun copied(
        writer: ChainWriter,
        open: PlatformBuffer,
        source: ReadBuffer,
    ) {
        writer.begun().links.beginIn(open, 0, ROOM, ROOM)
        writer.writeRange(source, OFFSET, LENGTH)
        writer.links.handedOn()
    }

    private companion object {
        const val OFFSET = 3
        const val LENGTH = 1200
        const val ROOM = 4096
        const val WARM_UP = 50_000
        const val ROUNDS = 8
        const val PER_ROUND = 1_000

        fun sourceOf(memory: BufferFactory): ReadBuffer =
            memory.allocate((OFFSET + LENGTH).bytes).apply {
                repeat(OFFSET + LENGTH) { writeByte(it.toByte()) }
                resetForRead()
            }
    }
}
