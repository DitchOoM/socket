package com.ditchoom.socket.nio.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.socket.io.PackingWriter
import com.ditchoom.socket.io.PendingWrite
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The seat's write paths, each forced by holding the socket's write at a chosen moment: no timing, no loops of tries.
 * The socket blocks inside a write until the test lets it go, so what queues meanwhile is decided, not raced.
 */
class SeatGathersInterleavingTest {
    /** A socket whose `n`th write waits at [gates]`[n]` (when there is one) and then takes [takes]`[n]` bytes (or all). */
    private class HeldSocket(
        private val gates: Map<Int, CountDownLatch> = emptyMap(),
        private val takes: Map<Int, Long> = emptyMap(),
    ) : Writev {
        val calls = ArrayList<String>()
        val entered = Array(8) { CountDownLatch(1) }

        override fun write(
            sources: Array<ByteBuffer?>,
            count: Int,
        ): Long {
            val n = calls.size
            calls += "${Thread.currentThread().name}:$count"
            entered[n].countDown()
            gates[n]?.await(10, TimeUnit.SECONDS)
            var left = takes[n] ?: Long.MAX_VALUE
            var total = 0L
            for (i in 0 until count) {
                val b = sources[i]!!
                val step = minOf(left, b.remaining().toLong()).toInt()
                b.position(b.position() + step)
                left -= step
                total += step
            }
            return total
        }
    }

    private class Loop : WriteInterest {
        val asks = ArrayList<String>()

        override val onLoop = false

        override fun armWrite() {
            asks += "armWrite"
        }

        override fun handOff() {
            asks += "handOff"
        }

        override fun closeLink() = error("nobody cancels here")
    }

    private class Write : PendingWrite() {
        override val buffer =
            BufferFactory.managed().allocate(4).also {
                it.writeInt(7)
                it.resetForRead()
            }
        var done = 0

        override fun written() {
            done++
        }

        override fun failed(cause: Throwable) = throw cause
    }

    private fun seat(
        socket: HeldSocket,
        loop: Loop,
        callerGathers: Int = SeatGathers.CALLER_GATHERS,
    ): Pair<SeatGathers, PackingWriter> {
        val gathers = SeatGathers(socket, loop, callerGathers)
        val writer = PackingWriter(gathers) { _, _ -> error("no suspended callers") }.also { gathers.writer = it }
        return gathers to writer
    }

    private fun submitted(vararg ws: Write) = ws.onEach { it.arm() }

    @Test
    fun writesQueuedWhileTheCallersWriteIsInTheKernelLeaveInItsNextGatherOnItsThread() {
        val release = CountDownLatch(1)
        val socket = HeldSocket(gates = mapOf(0 to release))
        val loop = Loop()
        val (_, writer) = seat(socket, loop)
        val (a, b, c) = submitted(Write(), Write(), Write())
        val caller = thread(name = "caller") { writer.submit(a) }
        assertTrue(socket.entered[0].await(10, TimeUnit.SECONDS))
        writer.submit(b) // queued behind the write in flight...
        writer.submit(c)
        release.countDown()
        caller.join(10_000)
        // ...and drained by the same caller, as one gather of both, with no hand-off.
        assertEquals(listOf("caller:1", "caller:2"), socket.calls)
        assertEquals(emptyList(), loop.asks)
        assertEquals(listOf(1, 1, 1), listOf(a.done, b.done, c.done))
    }

    @Test
    fun aCallerThatSpentItsGathersHandsTheRestToTheLoop() {
        val release = CountDownLatch(1)
        val socket = HeldSocket(gates = mapOf(0 to release))
        val loop = Loop()
        val (gathers, writer) = seat(socket, loop, callerGathers = 1)
        val (a, b) = submitted(Write(), Write())
        val caller = thread(name = "caller") { writer.submit(a) }
        assertTrue(socket.entered[0].await(10, TimeUnit.SECONDS))
        writer.submit(b)
        release.countDown()
        caller.join(10_000)
        assertEquals(listOf("caller:1"), socket.calls, "the caller wrote its one gather only")
        assertEquals(listOf("handOff"), loop.asks)
        assertEquals(0, b.done)
        thread(name = "loop") { gathers.resume() }.join(10_000)
        assertEquals(listOf("caller:1", "loop:1"), socket.calls)
        assertEquals(1, b.done)
    }

    @Test
    fun aFullSendBufferParksTheRestUntilTheLoopSeesTheSocketWritable() {
        val socket = HeldSocket(takes = mapOf(0 to 1L))
        val loop = Loop()
        val (gathers, writer) = seat(socket, loop)
        val (a) = submitted(Write())
        thread(name = "caller") { writer.submit(a) }.join(10_000)
        assertEquals(listOf("caller:1"), socket.calls, "one partial write, then no spinning")
        assertEquals(listOf("armWrite"), loop.asks)
        assertEquals(0, a.done)
        thread(name = "loop") { gathers.resume() }.join(10_000)
        assertEquals(listOf("caller:1", "loop:1"), socket.calls)
        assertEquals(1, a.done)
    }

    @Test
    fun aLoneWriteToAFreeLinkIsOneWriteOnTheCallersThreadAndNothingElse() {
        val socket = HeldSocket()
        val loop = Loop()
        val (_, writer) = seat(socket, loop)
        val (a) = submitted(Write())
        thread(name = "caller") { writer.submit(a) }.join(10_000)
        assertEquals(listOf("caller:1"), socket.calls)
        assertEquals(emptyList(), loop.asks)
        assertEquals(1, a.done)
    }
}
