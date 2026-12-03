package com.ditchoom.socket.quic.core.conn

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ManagedMemoryAccess
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.UnsafeMemory
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.managedMemoryAccess
import com.ditchoom.buffer.nativeMemoryAccess
import com.ditchoom.socket.quic.core.life.ConnEnd
import com.ditchoom.socket.quic.core.observe.ConnCounts
import com.ditchoom.socket.quic.core.testing.VirtualClock
import com.ditchoom.socket.quic.network
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * One prefix buffer without an address, shared by two senders of a datagram queue, as a WebTransport session shares its
 * encoded quarter stream id: each datagram carries the whole prefix, and the prefix is never written. The interleaving is
 * forced, not hoped for: the first sender's copy stops at the first moment the prefix stands moved, and the second
 * sender's whole offer runs there; a copy that never moves the prefix lets the second run after the first.
 */
class DatagramSharedSourceTests {
    @Test
    fun aSharedPrefixWithNeitherAddressNorArrayIsCopiedWholeIntoEachDatagram() = race(::Gated)

    @Test
    fun aSharedPrefixOverAHeapArrayIsCopiedWholeIntoEachDatagram() = race(::GatedArray)

    private fun race(gate: (PlatformBuffer, Pause) -> Gated) {
        val pause = Pause()
        val prefix = gate(heap(PREFIX), pause)
        assertNull(prefix.nativeMemoryAccess, "the prefix takes the copy path for a buffer without an address")
        val queue = DatagramQueue(DEPTH, Overflow.RefuseNew, BufferFactory.network(), VirtualClock(), ConnCounts())
        val first = heap(FIRST)
        val second = heap(SECOND)
        val failure = AtomicReference<Throwable>()
        val firstDone = CountDownLatch(1)
        val a =
            thread(name = "sender-a") {
                try {
                    assertEquals(Offered.Queued, queue.offer(prefix, PREFIX.size, first, FIRST.size))
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    // The prefix was never moved: the second sender goes after the first.
                    pause.release()
                    firstDone.countDown()
                }
            }
        val b =
            thread(name = "sender-b") {
                try {
                    assertTrue(pause.awaitMoved(), "the first sender neither moved the prefix nor finished")
                    assertEquals(Offered.Queued, queue.offer(prefix, PREFIX.size, second, SECOND.size))
                } catch (t: Throwable) {
                    failure.compareAndSet(null, t)
                } finally {
                    pause.secondDone()
                }
            }
        a.join()
        b.join()
        failure.get()?.let { throw AssertionError("a sender failed", it) }
        val carried = List(2) { carried(assertIs<DatagramSlot>(queue.take()), queue) }
        assertEquals(
            setOf((PREFIX + FIRST).toList(), (PREFIX + SECOND).toList()),
            carried.toSet(),
            "each datagram carries the whole prefix then its payload; the prefix stopped mid-copy: ${pause.stopped()}",
        )
        assertEquals(0, prefix.writes.get(), "the shared prefix's position and limit were never written")
        assertEquals(0, prefix.position())
        assertEquals(PREFIX.size, prefix.limit())
        queue.close(ConnEnd.Released)
    }

    private fun carried(
        slot: DatagramSlot,
        queue: DatagramQueue,
    ): List<Byte> {
        val bytes = assertIs<SlotMemory.Made>(slot.memory).bytes
        return List(slot.length) { UnsafeMemory.getByte(bytes.address + it) }.also {
            queue.done(slot)
            queue.left(1)
        }
    }

    /** The first sender's stop: held once, at the first moment the prefix stands moved, until the second is done. */
    class Pause {
        private val held = AtomicBoolean()
        private val moved = CountDownLatch(1)
        private val second = CountDownLatch(1)

        fun atMoved() {
            if (!held.compareAndSet(false, true)) return
            moved.countDown()
            second.await(WAIT_SECONDS, TimeUnit.SECONDS)
        }

        fun release() = moved.countDown()

        fun awaitMoved(): Boolean = moved.await(WAIT_SECONDS, TimeUnit.SECONDS)

        fun secondDone() = second.countDown()

        fun stopped(): Boolean = held.get()
    }

    /** A buffer with neither address nor array, whose position and limit writes are counted and paused at once moved. */
    open class Gated(
        private val inner: PlatformBuffer,
        private val pause: Pause,
    ) : ReadBuffer by inner {
        private val start = inner.position()
        val writes = AtomicInteger()

        override fun position(newPosition: Int) {
            writes.incrementAndGet()
            if (inner.position() != start) pause.atMoved()
            inner.position(newPosition)
            if (inner.position() != start) pause.atMoved()
        }

        override fun setLimit(limit: Int) {
            writes.incrementAndGet()
            inner.setLimit(limit)
        }
    }

    /** [Gated] over a heap array, which a copy may read directly. */
    class GatedArray(
        inner: PlatformBuffer,
        pause: Pause,
    ) : Gated(inner, pause),
        ManagedMemoryAccess by checkNotNull(inner.managedMemoryAccess)

    private fun heap(bytes: ByteArray): PlatformBuffer =
        BufferFactory.managed().allocate(bytes.size).apply {
            writeBytes(bytes)
            resetForRead()
        }

    private companion object {
        val PREFIX = byteArrayOf(0x7f, 0x11, 0x22, 0x33)
        val FIRST = byteArrayOf(1, 2, 3, 4, 5)
        val SECOND = byteArrayOf(9, 8, 7, 6, 5, 4)
        const val DEPTH = 4
        const val WAIT_SECONDS = 10L
    }
}
