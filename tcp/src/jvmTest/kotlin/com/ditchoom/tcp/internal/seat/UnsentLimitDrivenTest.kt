@file:OptIn(InternalIoApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import com.ditchoom.io.chunk.PackingWriter
import com.ditchoom.io.loop.LoopClock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The unsent limit driven through the real seat writer ([SeatGathers] and [PackingWriter]) with everything outside it forced: the
 * kernel is a fake that takes what the limit lets it and drains between turns, its readings are what the test says, and the clock
 * is a counter the test moves. Nothing here depends on how fast the machine is. `UnsentLimitSocketTest` keeps what a fake cannot
 * show: that a real kernel and a real loop deliver every byte of a long transfer inside the limit's bounds.
 */
class UnsentLimitDrivenTest {
    /** A kernel socket whose send queue holds what its low-water mark says and drains fully between turns, as a fast reader's does. */
    private class FakeKernel(
        private val kernelReadings: Boolean,
    ) : UnsentSocket,
        Writev {
        val lowats = ArrayList<Int>()
        var lowat = 0
        var queued = 0L
        var wireBytes = 0L

        override fun setUnsentLowat(bytes: Int): Boolean {
            lowats += bytes
            lowat = bytes
            return true
        }

        /** The kernel's own reading: what the send queue holds now. */
        override fun unsent(): Long = if (kernelReadings) queued else -1L

        override fun roundTripNanos(): Long = 0L

        /** A turn passes: the fast reader took everything. */
        fun drain() {
            queued = 0L
        }

        override fun write(
            sources: Array<ReadBuffer?>,
            count: Int,
        ): Long = take(sources, count, Long.MAX_VALUE)

        override fun writeCapped(
            sources: Array<ReadBuffer?>,
            count: Int,
            max: Long,
        ): Long = take(sources, count, max)

        /** Takes what is asked, up to [max] and up to the low-water mark's room: the kernel stops a write there. */
        private fun take(
            sources: Array<ReadBuffer?>,
            count: Int,
            max: Long,
        ): Long {
            // Linux stops a write at the mark; Darwin's mark only moves the writable event, so there the byte allowance (max) is the limit.
            var room = minOf(max, if (lowat > 0 && !kernelReadings) maxOf(0L, lowat - queued) else Long.MAX_VALUE)
            var total = 0L
            for (i in 0 until count) {
                val b = sources[i]!!
                val n = minOf(room, b.remaining().toLong()).toInt()
                b.position(b.position() + n)
                room -= n
                total += n
            }
            queued += total
            wireBytes += total
            return total
        }
    }

    /** The loop: [late] says whether the whole turn before a wake was time nobody was there to refill the kernel. */
    private class Loop(
        private val clock: Clock,
        private val late: Boolean,
    ) : WriteInterest {
        override val onLoop = true
        var parkedAt = 0L

        override fun armWrite() = Unit

        override fun handOff() = Unit

        override fun closeLink() = Unit

        /** A late loop could first have refilled at the moment the writer parked: its whole turn was absence. */
        override fun readySince(now: Long): Long = if (late) parkedAt else now
    }

    private class Clock : LoopClock {
        var now = 1_000_000L

        override fun nanos(): Long = now
    }

    private class Rig(
        counted: Boolean,
        late: Boolean,
    ) {
        val clock = Clock()
        val kernel = FakeKernel(kernelReadings = counted)
        val loop = Loop(clock, late)
        val rule = UnsentRule()
        val limit: UnsentLimit =
            if (counted) UnsentLimit.Counted(rule, kernel) else UnsentLimit.KernelKept(rule, kernel)
        val gathers = SeatGathers(kernel, loop, SeatGathers.CALLER_GATHERS, WriteCoalescing.Adaptive, clock, limit = limit)
        val writer: PackingWriter = PackingWriter(gathers) { cont, result -> cont.resumeWith(result) }.also { gathers.writer = it }

        /** One turn: the loop's clock moves [turn] ns, the fast reader drains everything, and the loop resumes the parked write. */
        fun turn(turn: Long) {
            loop.parkedAt = clock.now
            clock.now += turn
            kernel.drain()
            gathers.resume()
        }
    }

    /** Cancels [write] and turns the loop until the seat has settled it, so the test scope has nothing left to wait for. */
    private fun TestScope.finish(
        rig: Rig,
        write: Job,
    ) {
        write.cancel()
        var turns = 0
        while (!write.isCompleted && turns++ < 400) {
            runCurrent()
            rig.turn(TURN_NANOS)
        }
        runCurrent()
        assertTrue(write.isCompleted, "the cancelled write settled in $turns turns")
    }

    private fun message(bytes: Int): ReadBuffer =
        BufferFactory.managed().allocate(bytes.bytes).also {
            it.position(0)
            it.setLimit(bytes)
        }

    @Test
    fun aFastReaderAndALateLoopRaiseTheLimitToTheCeilingAndTheKernelsMarkFollows() =
        runTest {
            for (counted in listOf(false, true)) {
                val rig = Rig(counted, late = true)
                val write = launch(start = CoroutineStart.UNDISPATCHED) { rig.writer.write(message(32 * 1024 * 1024)) }
                repeat(40) { rig.turn(TURN_NANOS) }
                finish(rig, write)
                val label = if (counted) "counted (Darwin)" else "kernel kept (Linux)"
                assertTrue(rig.limit.limit > UnsentRule.FLOOR, "$label: the limit rose above its floor: ${rig.limit.limit}")
                assertEquals(
                    UnsentRule.CEILING,
                    rig.limit.limit,
                    "$label: a loop absent each whole turn doubles the limit up to the ceiling",
                )
                val expectedMark = if (counted) UnsentRule.CEILING / 2 else UnsentRule.CEILING
                assertEquals(expectedMark.toInt(), rig.kernel.lowats.last(), "$label: the kernel's mark follows the limit")
                val marks = rig.kernel.lowats
                val raisedOnly = (1 until marks.size).all { marks[it] >= marks[it - 1] }
                assertTrue(raisedOnly, "$label: a rising limit only raised the mark: ${rig.kernel.lowats}")
            }
        }

    @Test
    fun aPromptLoopLeavesTheLimitAtItsFloor() =
        runTest {
            for (counted in listOf(false, true)) {
                val rig = Rig(counted, late = false)
                val write = launch(start = CoroutineStart.UNDISPATCHED) { rig.writer.write(message(8 * 1024 * 1024)) }
                repeat(40) { rig.turn(TURN_NANOS) }
                finish(rig, write)
                assertEquals(UnsentRule.FLOOR, rig.limit.limit, "counted=$counted: a loop that was never absent has nothing to make up")
                assertTrue(rig.kernel.wireBytes > 0, "the transfer moved")
            }
        }

    @Test
    fun everyByteTheLimitLetsThroughIsOneTheKernelTookAndNoneIsLost() =
        runTest {
            val total = 4 * 1024 * 1024
            val rig = Rig(counted = false, late = true)
            val write = launch(start = CoroutineStart.UNDISPATCHED) { rig.writer.write(message(total)) }
            var turns = 0
            while (!write.isCompleted && turns++ < 400) {
                rig.turn(TURN_NANOS)
                testScheduler.runCurrent()
            }
            assertTrue(write.isCompleted, "the write finished in $turns turns")
            assertEquals(total.toLong(), rig.kernel.wireBytes)
        }

    private companion object {
        /** Two milliseconds of the loop's clock per turn: above the stall floor, with no real time spent. */
        const val TURN_NANOS = 2_000_000L
    }
}
