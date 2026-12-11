@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.transport.io.GatherStart
import com.ditchoom.transport.io.PackingWriter
import com.ditchoom.transport.io.PendingWrite
import com.ditchoom.transport.loop.InternalSocketLoopApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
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
        val wire = ArrayList<Int>()
        val entered = Array(8) { CountDownLatch(1) }

        override fun write(
            sources: Array<ReadBuffer?>,
            count: Int,
        ): Long {
            val n = calls.size
            calls += "${Thread.currentThread().name}:$count"
            entered[n].countDown()
            gates[n]?.await(10, TimeUnit.SECONDS)
            var left = takes[n] ?: Long.MAX_VALUE
            var total = 0L
            for (i in 0 until count) {
                val b = sources[i]!!.nioBytes()
                val step = minOf(left, b.remaining().toLong()).toInt()
                repeat(step) { wire += b.get().toInt() }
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

    private class Write(
        id: Int = 7,
    ) : PendingWrite() {
        override val buffer =
            BufferFactory.managed().allocate(4.bytes).also {
                it.writeInt(id)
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
        val gathers = SeatGathers(socket, loop, callerGathers, WriteCoalescing.Turn)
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

    @Test
    fun writesQueuedWhileAHandedOffGatherWaitsForTheLoopJoinItInOneWritev() {
        val release = CountDownLatch(1)
        val socket = HeldSocket(gates = mapOf(0 to release))
        val loop = Loop()
        val (gathers, writer) = seat(socket, loop, callerGathers = 1)
        val ws = submitted(*Array(4) { Write(it) })
        val caller = thread(name = "caller") { writer.submit(ws[0]) }
        assertTrue(socket.entered[0].await(10, TimeUnit.SECONDS))
        writer.submit(ws[1])
        release.countDown()
        caller.join(10_000)
        assertEquals(listOf("handOff"), loop.asks, "the caller spent its gather; write 1 waits for the loop")
        writer.submit(ws[2])
        writer.submit(ws[3])
        thread(name = "loop") { gathers.resume() }.join(10_000)
        assertEquals(listOf("caller:1", "loop:3"), socket.calls, "what queued before the loop's turn joined the gather")
        assertEquals(List(4) { listOf(0, 0, 0, it) }.flatten(), socket.wire, "every write once, whole, in order")
        assertEquals(List(4) { 1 }, ws.map { it.done })
    }

    /** Makes the link contended: two writes queue behind one held in the kernel, and leave as a gather of two. */
    private fun contend(
        socket: HeldSocket,
        release: CountDownLatch,
        writer: PackingWriter,
    ) {
        val (a, b, c) = submitted(Write(-1), Write(-1), Write(-1))
        val caller = thread(name = "caller") { writer.submit(a) }
        assertTrue(socket.entered[0].await(10, TimeUnit.SECONDS))
        writer.submit(b)
        writer.submit(c)
        release.countDown()
        caller.join(10_000)
        assertEquals(listOf("caller:1", "caller:2"), socket.calls)
    }

    private fun message(id: Int) =
        BufferFactory.managed().allocate(4.bytes).also {
            it.writeInt(id)
            it.resetForRead()
        }

    @Test
    fun onAContendedLinkTheFreeLinkWriterWaitsOneTurnAndTheWritersInThatTurnLeaveInItsGather() {
        val release = CountDownLatch(1)
        val socket = HeldSocket(gates = mapOf(0 to release))
        val loop = Loop()
        val gathers = SeatGathers(socket, loop, coalescing = WriteCoalescing.Turn)
        val writer = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }
        contend(socket, release, writer)
        socket.calls.clear()
        socket.wire.clear()
        // One thread, so the order is decided: writer 0 finds the link free but contended, and waits out one turn;
        // writers 1..3 run in that turn and queue behind it.
        runBlocking {
            repeat(4) { id -> launch { writer.write(message(id)) } }
        }
        assertEquals(1, socket.calls.size, "one gather: ${socket.calls}")
        assertTrue(socket.calls.single().endsWith(":4"), "the gather carried all four: ${socket.calls}")
        assertEquals(List(4) { listOf(0, 0, 0, it) }.flatten(), socket.wire, "every write once, whole, in order")
        assertEquals(emptyList(), loop.asks, "no hop to the loop")
    }

    @Test
    fun aGatherOfOneTurnsTheImmediateWriteBackOn() {
        val release = CountDownLatch(1)
        val socket = HeldSocket(gates = mapOf(0 to release))
        val loop = Loop()
        val gathers = SeatGathers(socket, loop, coalescing = WriteCoalescing.Turn)
        val writer = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }
        contend(socket, release, writer)
        val events = ArrayList<String>()
        runBlocking {
            // Contended: the writer waits out a turn, so the other coroutine runs before its write.
            launch {
                writer.write(message(7))
                events += "write:${socket.calls.size}"
            }
            launch { events += "turn" }
        }
        assertEquals(listOf("turn", "write:3"), events, "a contended link's writer let the turn run first")
        events.clear()
        runBlocking {
            // That gather carried one write: the link is quiet, and the next write goes out at once.
            launch {
                writer.write(message(8))
                events += "write:${socket.calls.size}"
            }
            launch { events += "turn" }
        }
        assertEquals(listOf("write:4", "turn"), events, "a quiet link's writer wrote before anything else ran")
        assertEquals(emptyList(), loop.asks)
    }

    @Test
    fun aDeferredOwnerCancelledInItsTurnLeavesItsBytesUnwrittenAndTheWritersBehindItStillLeave() {
        val release = CountDownLatch(1)
        val socket = HeldSocket(gates = mapOf(0 to release))
        val loop = Loop()
        val gathers = SeatGathers(socket, loop, coalescing = WriteCoalescing.Turn)
        val writer = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }
        contend(socket, release, writer)
        socket.wire.clear()
        var behind = false
        runBlocking {
            val owner = launch { writer.write(message(1)) } // defers, then waits out its turn
            launch {
                writer.write(message(2)) // queues behind the owner
                behind = true
            }
            launch { owner.cancel() } // cancelled in the owner's turn, before its gather starts
        }
        assertEquals(listOf("1", "2", "1"), socket.calls.map { it.substringAfter(':') }, "one more gather, of one write")
        assertEquals(listOf(0, 0, 0, 2), socket.wire, "the cancelled owner's bytes were never touched")
        assertTrue(behind, "the write queued behind it was written and completed")
    }

    @Test
    fun underImmediateCoalescingAContendedLinkStillWritesAtOnceAndNeverYields() {
        val release = CountDownLatch(1)
        val socket = HeldSocket(gates = mapOf(0 to release))
        val loop = Loop()
        val gathers = SeatGathers(socket, loop, coalescing = WriteCoalescing.Immediate)
        val writer = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }
        contend(socket, release, writer)
        val events = ArrayList<String>()
        runBlocking {
            // The last gather carried several writes, yet the writer writes before the other coroutine gets a turn.
            launch {
                writer.write(message(7))
                events += "write:${socket.calls.size}"
            }
            launch { events += "turn" }
        }
        assertEquals(GatherStart.Now, gathers.start)
        assertEquals(listOf("write:3", "turn"), events, "no yield: the write went out first, alone")
        assertEquals("1", socket.calls.last().substringAfter(':'), "a gather of one")
        assertEquals(emptyList(), loop.asks)
    }

    @Test
    fun anAdaptiveSeatTurnsOnOnlyOnceItsOwnSendsAreMeasuredDear() {
        var clockNanos = 0L
        var sendCost = 700L
        val timed =
            Writev { sources, count ->
                clockNanos += sendCost
                var taken = 0L
                for (i in 0 until count) {
                    val b = sources[i]!!.nioBytes()
                    taken += b.remaining()
                    b.position(b.limit())
                }
                taken
            }
        val loop = Loop()
        val gathers = SeatGathers(timed, loop, coalescing = WriteCoalescing.Adaptive, clock = { clockNanos }, start = SendCostLevel.Cheap)
        val writer = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }
        runBlocking { repeat(SendCost.SAMPLE_EVERY * (SendCost.WARMUP + 1)) { writer.write(message(it)) } }
        assertEquals(GatherStart.Now, gathers.mayDefer, "cheap sends: the immediate path")
        sendCost = 10_000L
        runBlocking { repeat(SendCost.SAMPLE_EVERY * 20) { writer.write(message(it)) } }
        assertEquals(GatherStart.AfterCallersTurn, gathers.mayDefer, "dear sends: the turn")
        sendCost = 700L
        runBlocking { repeat(SendCost.SAMPLE_EVERY * 40) { writer.write(message(it)) } }
        assertEquals(GatherStart.Now, gathers.mayDefer, "cheap again: back to the immediate path")
    }

    private fun firstWriteWaitsItsTurn(start: SendCostLevel): Boolean {
        val release = CountDownLatch(1)
        val socket = HeldSocket(gates = mapOf(0 to release))
        val gathers = SeatGathers(socket, Loop(), coalescing = WriteCoalescing.Adaptive, start = start)
        val writer = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }
        contend(socket, release, writer)
        val events = ArrayList<String>()
        runBlocking {
            launch {
                writer.write(message(7))
                events += "write"
            }
            launch { events += "turn" }
        }
        return events == listOf("turn", "write")
    }

    @Test
    fun aSeatStartedDearYieldsFromItsFirstContendedGatherAndOneStartedCheapDoesNot() {
        assertTrue(firstWriteWaitsItsTurn(SendCostLevel.Dear))
        assertTrue(!firstWriteWaitsItsTurn(SendCostLevel.Cheap))
    }

    @Test
    fun aSeatStartedDearFallsBackToTheImmediatePathWhenItsSendsMeasureCheap() {
        var clockNanos = 0L
        val cheapSend =
            Writev { sources, count ->
                clockNanos += 700L
                var taken = 0L
                for (i in 0 until count) {
                    val b = sources[i]!!.nioBytes()
                    taken += b.remaining()
                    b.position(b.limit())
                }
                taken
            }
        val gathers =
            SeatGathers(cheapSend, Loop(), coalescing = WriteCoalescing.Adaptive, clock = { clockNanos }, start = SendCostLevel.Dear)
        val writer = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }
        assertEquals(GatherStart.AfterCallersTurn, gathers.mayDefer)
        runBlocking { repeat(SendCost.SAMPLE_EVERY * 40) { writer.write(message(it)) } }
        assertEquals(GatherStart.Now, gathers.mayDefer)
    }
}
