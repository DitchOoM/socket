package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals

/** A descriptor closed under a read may be another file's by the time the kernel looks at it. */
class DescriptorReadsTests {
    private class Scripted(
        private val read: () -> Long,
    ) : Descriptor {
        var closed = 0

        /** The thread that closed it. */
        @Volatile
        var closedBy: Thread? = null

        override fun readCached(
            at: Long,
            address: Long,
            count: Int,
        ): Long {
            assertEquals(0, closed, "asked with a number that was given back")
            return read().also { assertEquals(0, closed, "closed under the read") }
        }

        override fun close() {
            closed++
            closedBy = Thread.currentThread()
        }
    }

    private val room get() = BufferFactory.Default.allocate(8.bytes)

    /** A hand-over that closes at once, where the last read is. */
    private val here: (() -> Unit) -> Unit = { it() }

    @Test
    fun aCloseUnderAReadWaitsForItAndNoLaterReadHasTheNumber() {
        lateinit var reads: DescriptorReads
        val descriptor =
            Scripted {
                // The close comes while the read is in the kernel, twice.
                repeat(2) { reads.close().fold({ }, { error("$it") }) }
                assertEquals(FromCache.Closed, reads.read(0, room))
                8
            }
        reads = DescriptorReads(descriptor, here)
        assertEquals(FromCache.got(8), reads.read(0, room))
        assertEquals(1, descriptor.closed, "the last read out closes it")
        assertEquals(FromCache.Closed, reads.read(0, room))
        assertEquals(1, descriptor.closed)
    }

    @Test
    fun withNoReadUnderWayTheCloserClosesItOnce() {
        val descriptor = Scripted { 0 }
        val reads = DescriptorReads(descriptor, here)
        repeat(2) { reads.close().fold({ }, { error("$it") }) }
        assertEquals(1, descriptor.closed)
    }

    @Test
    fun whatTheKernelSaysIsOneOfTheAnswers() {
        fun answer(said: Long) = DescriptorReads(Scripted { said }, here).read(0, room)
        // No bytes is no end: Linux 5.9 and 5.10 say 0 to a read of a file that goes on, and only the lane's read says the end.
        assertEquals(FromCache.NoBytes, answer(0))
        // Older kernels say EAGAIN at the end of a file too; the lane, which reads it, finds out. Nothing here asks the system for the size.
        assertEquals(FromCache.Missing, answer(-11))
        assertEquals(FromCache.NoLibrary, answer(Descriptor.NO_LIBRARY))
        for (no in listOf(95L, 38L, 22L)) assertEquals(FromCache.Unsupported, answer(-no))
        assertEquals(FromCache.Missing, answer(-5), "the plain read tells what is wrong")
    }

    @Test
    fun aSignalIsNoAnswerAndTheBytesGoWhereTheRoomIs() {
        val said = ArrayDeque(listOf(-4L, 3L))
        val into = room
        into.position(2)
        assertEquals(FromCache.got(3), DescriptorReads(Scripted { said.removeFirst() }, here).read(0, into))
        assertEquals(5, into.position())
    }

    /** The close of a descriptor is a call that may wait for the volume, which the thread of a caller (an app's main thread) must not do. */
    @Test
    fun theLastReadOutLeavesTheClosingToTheHandOver() {
        lateinit var reads: DescriptorReads
        val descriptor =
            Scripted {
                // The closer comes while the read is in the kernel: the read is the last one out.
                reads.close().fold({ }, { error("$it") })
                8
            }
        val lane =
            java.util.concurrent.Executors
                .newSingleThreadExecutor { Thread(it, "a-lane") }
        try {
            reads = DescriptorReads(descriptor) { close -> lane.submit(close).get() }
            val caller = Thread.currentThread()
            assertEquals(FromCache.got(8), reads.read(0, room))
            assertEquals(1, descriptor.closed)
            assertEquals("a-lane", descriptor.closedBy?.name, "closed on the caller's thread: ${descriptor.closedBy === caller}")
        } finally {
            lane.shutdown()
        }
    }
}
