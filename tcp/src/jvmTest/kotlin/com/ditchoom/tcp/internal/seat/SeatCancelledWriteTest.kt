@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.NowWrite
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.chunk.Went
import com.ditchoom.io.chunk.WhatWent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A write never returns to its caller, cancelled or not, while a gather may still read its memory. Forced: another
 * thread's `writev` holds the caller's buffer, the test cancels the caller, and only then lets the `writev` go. Android's
 * `SocketChannelImpl.close()` does not wait for a write in progress (JDK 11+'s does), so closing the channel is not the
 * wait: the seat's own is.
 *
 * And the message rule: a cancel ends no link. A write with no byte out is taken back; one with part out goes on from a copy
 * of what is unsent, so the caller leaves at once and the peer never sees half a message. A deadline that passes before any
 * byte left ends no link either; with part out it does.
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

    /** A socket whose `writev` takes what [takes] says for each call (nothing after the list ends) and moves positions as a channel does. */
    private class MeteredSocket(
        private val takes: List<Int>,
    ) : Writev {
        var calls = 0
        val wire = StringBuilder()

        override fun write(
            sources: Array<ReadBuffer?>,
            count: Int,
        ): Long {
            var left = takes.getOrElse(calls++) { 0 }
            var total = 0L
            for (i in 0 until count) {
                val b = sources[i]!!
                val n = minOf(left, b.remaining())
                for (k in 0 until n) wire.append(b.get(b.position() + k).toInt().toChar())
                b.position(b.position() + n)
                left -= n
                total += n
            }
            return total
        }
    }

    /** The loop of a parked seat: a caller that gave up wakes it, and it settles the gather at once, as the seat's loop does. */
    private class ParkedLoop(
        private val events: ConcurrentLinkedQueue<String>,
    ) : WriteInterest {
        lateinit var gathers: SeatGathers
        override val onLoop = false

        override fun armWrite() = Unit

        override fun handOff() = Unit

        private var closed = false

        override fun sweepSoon() {
            gathers.sweep()
            // The loop's detach comes after the sweep that closed the link: what the gather holds fails with it.
            if (closed) gathers.abandon(IllegalStateException("closed"))
        }

        override fun closeLink() {
            events += "link closed"
            closed = true
        }
    }

    private fun text(s: String): ReadBuffer =
        BufferFactory.managed().allocate(s.length.bytes).also { b ->
            s.forEach { b.writeByte(it.code.toByte()) }
            b.resetForRead()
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

    /**
     * Lets the caller's own thread run every turn the cancel queued for it, with no wait on a clock: its dispatcher is FIFO, so a
     * task queued after the cancel runs after the cancel's resumption and after the completion that resumption queues. When this
     * returns, a caller that would have returned has returned (and said so in the events).
     */
    private fun passTurnsOn(callerContext: kotlin.coroutines.CoroutineContext) {
        val passed = CountDownLatch(1)
        kotlinx.coroutines.CoroutineScope(callerContext).launch {
            kotlinx.coroutines.yield()
            kotlinx.coroutines.yield()
            passed.countDown()
        }
        assertTrue(passed.await(10, TimeUnit.SECONDS), "the caller's thread ran no turn after the cancel")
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
        val callerContext =
            java.util.concurrent.atomic
                .AtomicReference<kotlin.coroutines.CoroutineContext?>(null)
        val caller =
            thread(name = "caller") {
                runBlocking {
                    callerContext.set(coroutineContext)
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
        // Whatever else runs, the caller must not return while writev 1 holds its buffer: its thread runs every turn the cancel gave it.
        passTurnsOn(callerContext.get()!!)
        assertTrue("caller returned" !in events, "returned under the kernel's read: $events")
        second.countDown()
        caller.join(10_000)
        owner.join(10_000)
        assertEquals(listOf("writev 0 over", "writev 1 over", "caller returned"), events.toList(), "a cancel must end no link")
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
        val callerContext =
            java.util.concurrent.atomic
                .AtomicReference<kotlin.coroutines.CoroutineContext?>(null)
        val caller =
            thread(name = "caller") {
                runBlocking {
                    callerContext.set(coroutineContext)
                    victim.set(launch(start = CoroutineStart.UNDISPATCHED) { now.await() })
                    victim.get()!!.join()
                    events += "caller returned"
                }
            }
        while (victim.get() == null) Thread.onSpinWait()
        victim.get()!!.cancel()
        passTurnsOn(callerContext.get()!!)
        assertTrue("caller returned" !in events, "returned under the kernel's read: $events")
        gate.countDown()
        caller.join(10_000)
        loop.join(10_000)
        assertEquals(listOf("writev 0 over", "writev 1 over", "caller returned"), events.toList(), "a cancel must end no link")
        // And its write is free for the next caller, not mistaken for the one that ended.
        assertEquals(Unit, writer.writeNow(buffer()), "free, and the socket took it at once")
    }

    private fun parkedSeat(
        takes: List<Int>,
        events: ConcurrentLinkedQueue<String>,
    ): Triple<MeteredSocket, SeatGathers, PackingWriter> {
        val socket = MeteredSocket(takes)
        val loop = ParkedLoop(events)
        val gathers = SeatGathers(socket, loop, SeatGathers.CALLER_GATHERS, WriteCoalescing.Turn)
        loop.gathers = gathers
        val writer = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }
        return Triple(socket, gathers, writer)
    }

    @Test
    fun aCancelWithPartOfTheMessageOutLetsTheCallerLeaveAtOnceAndTheRestGoesFromACopy() =
        kotlinx.coroutines.test.runTest {
            val events = ConcurrentLinkedQueue<String>()
            // The socket takes two bytes, then nothing (full), then everything.
            val (socket, gathers, writer) = parkedSeat(listOf(2, 0, 100), events)
            val mine = text("abcd")
            val write = launch(start = CoroutineStart.UNDISPATCHED) { writer.write(mine) }
            write.cancel()
            runCurrent()
            assertTrue(write.isCancelled && write.isCompleted, "the caller waited for a socket that is full")
            assertTrue("link closed" !in events, "a cancel ended the link: $events")
            for (i in 0 until 4) (mine as com.ditchoom.buffer.WriteBuffer).set(i, 'z'.code.toByte()) // its memory is its own again
            gathers.resume()
            assertEquals("abcd", socket.wire.toString(), "half a message, or the caller's reused memory, reached the wire")
        }

    @Test
    fun aCancelWithNoByteOutTakesTheWriteBackAndTheLinkGoesOn() =
        kotlinx.coroutines.test.runTest {
            val events = ConcurrentLinkedQueue<String>()
            val (socket, gathers, writer) = parkedSeat(listOf(0, 100, 100), events)
            val write = launch(start = CoroutineStart.UNDISPATCHED) { writer.write(text("abcd")) }
            write.cancel()
            runCurrent()
            assertTrue(write.isCancelled && write.isCompleted)
            assertTrue("link closed" !in events)
            launch(start = CoroutineStart.UNDISPATCHED) { writer.write(text("xy")) }
            gathers.resume()
            assertEquals("xy", socket.wire.toString(), "a write the caller took back reached the wire")
        }

    @Test
    fun aDeadlineThatPassesBeforeAnyByteLeftEndsNoLink() =
        kotlinx.coroutines.test.runTest {
            val events = ConcurrentLinkedQueue<String>()
            val (_, _, writer) = parkedSeat(listOf(0), events)
            val asks = WhatWent()
            val write =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    kotlin.runCatching { kotlinx.coroutines.withTimeout(10) { writer.write(text("abcd"), asks) } }
                }
            advanceTimeBy(11)
            runCurrent()
            assertTrue(write.isCompleted)
            assertEquals(Went.Nothing, asks.went(), "the caller would end a link nothing of the write left")
            assertTrue("link closed" !in events)
        }

    @Test
    fun aDeadlineThatPassesWithPartOfTheMessageOutEndsTheLink() =
        kotlinx.coroutines.test.runTest {
            val events = ConcurrentLinkedQueue<String>()
            val (_, _, writer) = parkedSeat(listOf(2), events)
            val asks = WhatWent()
            val write =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    kotlin.runCatching { kotlinx.coroutines.withTimeout(10) { writer.write(text("abcd"), asks) } }
                }
            advanceTimeBy(11)
            runCurrent()
            assertTrue(write.isCompleted)
            assertEquals(2, assertIs<Went.Part>(asks.went(), "part of the message is out: the caller must end the link").bytes)
            assertTrue("link closed" in events, "the link stayed open under half a message: $events")
        }

    /**
     * Windows, run 53225495529: the bound of a write passed with all but two bytes out, and the socket became writable in the same turn of the
     * loop. The sweep ended the link for the part that was out, and the gather then went on and wrote the last bytes to the ended link: the
     * caller was told the message was whole (no timeout), the link was reset under it, and the next write found it closed.
     * Forced: the socket takes 2 bytes, the deadline passes (the loop's sweep ends the link), and the socket would take the rest.
     */
    @Test
    fun aLinkEndedForAPartOutWritesNoMoreOfItAndItsCallerIsToldPart() =
        kotlinx.coroutines.test.runTest {
            val events = ConcurrentLinkedQueue<String>()
            val (socket, gathers, writer) = parkedSeat(listOf(2, 100), events)
            val asks = WhatWent()
            val write =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    kotlin.runCatching { kotlinx.coroutines.withTimeout(10) { writer.write(text("abcd"), asks) } }
                }
            advanceTimeBy(11)
            runCurrent()
            assertTrue(write.isCompleted)
            gathers.resume()
            assertTrue("link closed" in events, "the link stayed open under half a message: $events")
            assertEquals("ab", socket.wire.toString(), "the gather wrote to a link that was ended")
            assertEquals(2, assertIs<Went.Part>(asks.went(), "the caller must hear that a part is out").bytes)
        }
}
