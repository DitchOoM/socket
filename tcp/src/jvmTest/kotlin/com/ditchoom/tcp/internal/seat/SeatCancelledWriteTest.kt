@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.transport.io.NowWrite
import com.ditchoom.transport.io.PackingWriter
import com.ditchoom.transport.loop.InternalSocketLoopApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A write never returns to its caller, cancelled or not, while a gather may still read its memory. Forced: another
 * thread's `writev` holds the caller's buffer, the test cancels the caller, and only then lets the `writev` go. Android's
 * `SocketChannelImpl.close()` does not wait for a write in progress (JDK 11+'s does), so closing the channel is not the
 * wait: the seat's own is.
 */
class SeatCancelledWriteTest {
    /** The `n`th `writev` holds at [gates]`[n]`, then ends; [events] says where each thread was. */
    private class HeldSocket(
        private val gates: Map<Int, CountDownLatch>,
        private val events: ConcurrentLinkedQueue<String>,
        private val takesNothingAt: Int = -1,
    ) : Writev {
        private var calls = 0
        val entered = Array(4) { CountDownLatch(1) }

        override fun write(
            sources: Array<ReadBuffer?>,
            count: Int,
        ): Long {
            val n = calls++
            entered[n].countDown()
            gates[n]?.await(10, TimeUnit.SECONDS)
            events += "writev $n over"
            if (n == takesNothingAt) return 0L
            var total = 0L
            for (i in 0 until count) total += sources[i]!!.remaining()
            return total
        }
    }

    /** `closeLink` as Android's channel does it: returns at once, the `writev` in progress carries on. */
    private class Loop(
        private val events: ConcurrentLinkedQueue<String>,
    ) : WriteInterest {
        override val onLoop = false

        override fun armWrite() = Unit

        override fun handOff() = Unit

        override fun closeLink() {
            events += "link closed"
        }
    }

    private fun buffer(): ReadBuffer =
        BufferFactory.managed().allocate(4.bytes).also {
            it.writeInt(1)
            it.resetForRead()
        }

    @Test
    fun aCallerCancelledWhileItsOwnBytesAreInAnotherThreadsSecondGatherWaitsForIt() {
        val first = CountDownLatch(1)
        val second = CountDownLatch(1)
        val events = ConcurrentLinkedQueue<String>()
        val socket = HeldSocket(mapOf(0 to first, 1 to second), events)
        val gathers = SeatGathers(socket, Loop(events), SeatGathers.CALLER_GATHERS, WriteCoalescing.Turn)
        val writer = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }
        val owner = thread(name = "owner") { runBlocking { writer.write(buffer()) } }
        assertTrue(socket.entered[0].await(10, TimeUnit.SECONDS))
        val queued = CountDownLatch(1)
        val victim =
            java.util.concurrent.atomic
                .AtomicReference<Job?>(null)
        val caller =
            thread(name = "caller") {
                runBlocking {
                    victim.set(launch(start = CoroutineStart.UNDISPATCHED) { writer.write(buffer()) })
                    queued.countDown()
                    victim.get()!!.join()
                    events += "caller returned"
                }
            }
        assertTrue(queued.await(10, TimeUnit.SECONDS))
        first.countDown() // the owner's drain now takes the caller's bytes into its second writev, which is held
        assertTrue(socket.entered[1].await(10, TimeUnit.SECONDS))
        victim.get()!!.cancel()
        // Whatever else runs, the caller must not return while writev 1 holds its buffer.
        Thread.sleep(300)
        assertTrue("caller returned" !in events, "returned under the kernel's read: $events")
        second.countDown()
        caller.join(10_000)
        owner.join(10_000)
        assertEquals(listOf("writev 0 over", "link closed", "writev 1 over", "caller returned"), events.toList())
    }

    @Test
    fun aNowWriteCallerCancelledWhileTheLoopsWritevHoldsItsBufferLeavesOnlyWhenItIsOver() {
        val gate = CountDownLatch(1)
        val events = ConcurrentLinkedQueue<String>()
        // The inline write takes nothing (a full send buffer), so the write waits for the loop; the loop's writev is held.
        val socket = HeldSocket(mapOf(1 to gate), events, takesNothingAt = 0)
        val gathers = SeatGathers(socket, Loop(events), SeatGathers.CALLER_GATHERS, WriteCoalescing.Turn)
        val writer = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }
        val now = writer.writeNow(buffer()) as NowWrite
        val loop = thread(name = "loop") { gathers.resume() }
        assertTrue(socket.entered[1].await(10, TimeUnit.SECONDS))
        val victim =
            java.util.concurrent.atomic
                .AtomicReference<Job?>(null)
        val caller =
            thread(name = "caller") {
                runBlocking {
                    victim.set(launch(start = CoroutineStart.UNDISPATCHED) { now.await() })
                    victim.get()!!.join()
                    events += "caller returned"
                }
            }
        while (victim.get() == null) Thread.onSpinWait()
        victim.get()!!.cancel()
        Thread.sleep(300)
        assertTrue("caller returned" !in events, "returned under the kernel's read: $events")
        gate.countDown()
        caller.join(10_000)
        loop.join(10_000)
        assertEquals(listOf("writev 0 over", "link closed", "writev 1 over", "caller returned"), events.toList())
        // And its write is free for the next caller, not mistaken for the one that ended.
        assertEquals(Unit, writer.writeNow(buffer()), "free, and the socket took it at once")
    }
}
