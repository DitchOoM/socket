@file:OptIn(ExperimentalForeignApi::class, InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.Default
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.loop.LastWord
import com.ditchoom.io.loop.SeatedDescriptor
import com.ditchoom.tcp.OurDirection
import com.ditchoom.tcp.WhileDialing
import com.ditchoom.tcp.closeSocket
import com.ditchoom.tcp.setNonBlocking
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.AF_INET
import platform.posix.AF_UNIX
import platform.posix.SOCK_STREAM
import platform.posix.socket
import platform.posix.socketpair
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** What [LinuxSeatChannel] does with buffers, counts and errnos, on a pair of descriptors with no loop between them. */
class LinuxSeatChannelTests {
    private class End(
        fd: Int,
    ) {
        val descriptor = SeatedDescriptor(fd)
        val channel = LinuxSeatChannel(descriptor, OurDirection())

        fun close() {
            channel.closeNow()
            TcpSeat.loops
                .next { throw it }
                .neverSeated()
                .let(channel::offTheLoop)
        }
    }

    private fun withPair(block: (End, End) -> Unit) {
        val numbers = IntArray(2)
        check(numbers.usePinned { socketpair(AF_UNIX, SOCK_STREAM, 0, it.addressOf(0)) } == 0)
        numbers.forEach { setNonBlocking(it) }
        val ends = numbers.map { End(it) }
        try {
            block(ends[0], ends[1])
        } finally {
            ends.forEach { it.close() }
        }
    }

    private fun filled(
        size: Int,
        from: Int = 0,
        factory: BufferFactory = BufferFactory.Default,
    ): PlatformBuffer {
        val buffer = factory.allocate(size.bytes)
        for (i in 0 until size) buffer.writeByte(valueAt(from + i))
        buffer.resetForRead()
        return buffer
    }

    private fun valueAt(index: Int): Byte = (index % 251).toByte()

    /** Every byte that is there, checked against the sequence from [from]; how many there were. */
    private fun End.assertSequence(from: Int): Int {
        var at = from
        while (true) {
            val into = BufferFactory.Default.allocate(8192.bytes)
            val got = channel.read(into)
            into.resetForRead()
            while (into.remaining() > 0) assertEquals(valueAt(at), into.readByte(), "byte ${at++}")
            into.freeIfNeeded()
            if (got <= 0) return at - from
        }
    }

    @Test
    fun aGatherOfMorePartsThanOneCallTakesArrivesInOrderAndEveryPositionIsAtItsEnd() =
        withPair { a, b ->
            val parts = Array<ReadBuffer?>(150) { filled(size = 7, from = it * 7) }
            assertEquals(1050L, a.channel.write(parts, parts.size))
            parts.forEach { assertEquals(0, it!!.remaining()) }
            assertEquals(1050, b.assertSequence(from = 0))
            parts.forEach { (it as PlatformBuffer).freeIfNeeded() }
        }

    @Test
    fun aGatherTheKernelTakesPartOfGoesOnAtTheExactByteAcrossBuffers() =
        withPair { a, b ->
            val parts = Array<ReadBuffer?>(100) { filled(size = 9_973, from = it * 9_973) }
            var sent = 0L
            var arrived = 0
            var short = 0
            while (parts.any { it!!.remaining() > 0 }) {
                val from = parts.indexOfFirst { it!!.remaining() > 0 }
                val rest = parts.copyOfRange(from, parts.size)
                val left = rest.sumOf { it!!.remaining() }
                val took = a.channel.write(rest, rest.size)
                assertEquals(took, (left - rest.sumOf { it!!.remaining() }).toLong(), "the positions moved by what went")
                if (took < left) short++
                sent += took
                arrived += b.assertSequence(from = arrived)
            }
            assertTrue(short > 0, "the pair took all of it at once: nothing was cut")
            assertEquals(997_300L, sent)
            assertEquals(997_300, arrived)
            parts.forEach { (it as PlatformBuffer).freeIfNeeded() }
        }

    @Test
    fun memoryInAnArrayIsSentAndReceivedWhereItLies() =
        withPair { a, b ->
            val lone = filled(size = 300, factory = BufferFactory.managed())
            assertNotNull(lone.managedMemoryAccess, "this test is about an array")
            assertTrue(lone.nativeMemoryAccess == null)
            lone.position(100)
            assertEquals(200L, a.channel.write(arrayOf(lone), 1))
            val two = arrayOf<ReadBuffer?>(filled(100, from = 300, BufferFactory.managed()), filled(100, from = 400))
            assertEquals(200L, a.channel.write(two, 2))
            val into = BufferFactory.managed().allocate(1000.bytes)
            into.position(10)
            assertEquals(400, b.channel.read(into))
            assertEquals(410, into.position())
            for (i in 0 until 400) assertEquals(valueAt(100 + i), into.get(10 + i), "byte $i")
        }

    @Test
    fun nothingThereIsZeroAndThePeersEndIsItsOwnAnswer() =
        withPair { a, b ->
            val into = BufferFactory.Default.allocate(16.bytes)
            assertEquals(0, b.channel.read(into))
            assertEquals(0, b.channel.discard())
            assertEquals(0.milliseconds, b.channel.pauseBeforeRead, "an empty socket is no shortage")
            a.channel.endOutput()
            assertEquals(-1, b.channel.read(into))
            assertEquals(-1, b.channel.discard())
            into.freeIfNeeded()
        }

    @Test
    fun aShutDescriptorIsNeverCalled() =
        withPair { a, _ ->
            a.descriptor.shut(LastWord.End)
            val some = filled(4)
            val read = assertFailsWith<TransportException> { a.channel.read(some) }
            assertIs<TransportFailure.Closed>(read.failure)
            some.position(0)
            val write = assertFailsWith<TransportException> { a.channel.write(arrayOf(some), 1) }
            assertIs<TransportFailure.Closed>(write.failure)
            assertEquals(4, some.remaining(), "nothing of it went")
            some.freeIfNeeded()
        }

    /** A wake-up that was not for the connect: no error yet and no peer, so it goes on waiting instead of passing for a connection. */
    @Test
    fun aSocketWithNoPeerAndNoErrorIsStillConnecting() {
        val fd = socket(AF_INET, SOCK_STREAM, 0)
        setNonBlocking(fd)
        val end = End(fd)
        val dial = Dial("127.0.0.1", 9)
        assertFalse(end.channel.finishConnect(WhileDialing.To(Dialed.Target(dial))))
        end.close()
        withPair { a, _ -> assertTrue(a.channel.finishConnect(WhileDialing.To(Dialed.Target(dial)))) }
    }

    /** The kernel is short of memory: it is asked again after 2 ms, then after twice as long each time, up to 100 ms, and at once after it helped. */
    @Test
    fun aShortagePausesLongerEachTimeAndIsForgottenOnceSomethingMoved() {
        val calls = Fruitless()
        assertEquals(0.milliseconds, calls.pause)
        val pauses = List(9) { calls.shortage().let { calls.pause } }
        assertEquals(listOf(2, 4, 8, 16, 32, 64, 100, 100, 100).map { it.milliseconds }, pauses)
        calls.moved()
        assertEquals(0.milliseconds, calls.pause)
    }

    /** "Writable", and then nothing is taken: level-triggered, that would be said again at once, for as long as the shortage lasts. */
    @Test
    fun aSocketThatSaidReadyAndTookNothingPausesAndOneThatWasOnlyFullDoesNot() {
        val calls = Fruitless()
        calls.nothingMoved()
        calls.nothingMoved()
        assertEquals(0.milliseconds, calls.pause, "nobody said it was ready")
        calls.ready()
        calls.nothingMoved()
        assertEquals(2.milliseconds, calls.pause)
        calls.nothingMoved()
        assertEquals(2.milliseconds, calls.pause, "one word of the loop is one pause")
    }

    @Test
    fun aNumberNobodyHoldsIsFreeAgain() {
        val before = SeatedDescriptor.heldNow
        withPair { _, _ -> assertEquals(before + 2, SeatedDescriptor.heldNow) }
        assertEquals(before, SeatedDescriptor.heldNow)
        val next = socket(AF_INET, SOCK_STREAM, 0)
        closeSocket(next)
    }
}
