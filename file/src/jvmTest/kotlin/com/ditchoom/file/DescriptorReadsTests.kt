package com.ditchoom.file

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.bytes
import kotlin.test.Test
import kotlin.test.assertEquals

/** A descriptor closed under a read may be another file's by the time the kernel looks at it. */
class DescriptorReadsTests {
    private class Scripted(
        private val size: Long = 0,
        private val read: () -> Long,
    ) : Descriptor {
        var closed = 0

        override fun readCached(
            at: Long,
            address: Long,
            count: Int,
        ): Long {
            assertEquals(0, closed, "asked with a number that was given back")
            return read().also { assertEquals(0, closed, "closed under the read") }
        }

        override fun size() = size

        override fun close() {
            closed++
        }
    }

    private val room get() = BufferFactory.Default.allocate(8.bytes)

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
        reads = DescriptorReads(descriptor)
        assertEquals(FromCache.got(8), reads.read(0, room))
        assertEquals(1, descriptor.closed, "the last read out closes it")
        assertEquals(FromCache.Closed, reads.read(0, room))
        assertEquals(1, descriptor.closed)
    }

    @Test
    fun withNoReadUnderWayTheCloserClosesItOnce() {
        val descriptor = Scripted { 0 }
        val reads = DescriptorReads(descriptor)
        repeat(2) { reads.close().fold({ }, { error("$it") }) }
        assertEquals(1, descriptor.closed)
    }

    @Test
    fun whatTheKernelSaysIsOneOfTheAnswers() {
        fun answer(
            said: Long,
            at: Long = 0,
        ) = DescriptorReads(Scripted(size = 10) { said }).read(at, room)
        assertEquals(FromCache.End, answer(0))
        assertEquals(FromCache.Missing, answer(-11, at = 9))
        assertEquals(FromCache.End, answer(-11, at = 10), "older kernels say EAGAIN at the end")
        for (no in listOf(95L, 38L, 22L)) assertEquals(FromCache.Unsupported, answer(-no))
        assertEquals(FromCache.Missing, answer(-5), "the plain read tells what is wrong")
    }

    @Test
    fun aSignalIsNoAnswerAndTheBytesGoWhereTheRoomIs() {
        val said = ArrayDeque(listOf(-4L, 3L))
        val into = room
        into.position(2)
        assertEquals(FromCache.got(3), DescriptorReads(Scripted { said.removeFirst() }).read(0, into))
        assertEquals(5, into.position())
    }
}
