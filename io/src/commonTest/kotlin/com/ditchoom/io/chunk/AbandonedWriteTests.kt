@file:OptIn(InternalIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.io.InternalIoApi
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What a write becomes when its caller gives up while the link holds it: the message rule on writes. A write with no byte out
 * is taken back and the link goes on; one with part out is finished from a copy of what is unsent after a cancel (the caller
 * leaves at once, the peer never sees half a message) and ends the link only when it was a deadline that passed.
 *
 * The sink parks its gather the way a seat does while the socket is full: it takes bytes only when the test says how many, and
 * a caller that gave up wakes it to settle the write between two calls. Every order is chosen by the test; nothing sleeps.
 */
class AbandonedWriteTests {
    private class ParkedSink : GatherSink {
        lateinit var writer: PackingWriter
        val wire = StringBuilder()
        var linkEnds = 0
        private var staged = false

        override val cancelledCaller: CancelledCaller get() = CancelledCaller.WaitsForTheGather

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            staged = true
        }

        /** The link ends: the gather in flight fails with it. */
        override fun takenCancelled() {
            linkEnds++
            if (staged) {
                staged = false
                writer.gatherFailed(IllegalStateException("link ended"))
            }
        }

        /** A caller gave up: the loop (this sink, parked) settles the gather now. */
        override fun abandoned(expired: Boolean) {
            if (staged && !writer.sweepOwned()) staged = false
        }

        /** The socket took [n] bytes of the staged gather, in order. */
        fun take(n: Int) {
            check(staged) { "nothing staged" }
            var left = n
            var w: PendingWrite? = writer.stagedFirst
            var seen = 0
            while (w != null && seen < writer.stagedCount && left > 0) {
                val b = w.buffer
                val take = minOf(left, w.unsent)
                for (i in 0 until take) wire.append(b.get(w.unsentFrom + i).toInt().toChar())
                left -= take
                seen++
                w = w.nextInBatch
            }
            staged = writer.advance((n - left).toLong())
        }

        val parked: Boolean get() = staged
    }

    private val sink = ParkedSink()
    private val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }.also { sink.writer = it }

    private fun text(s: String): ReadBuffer =
        BufferFactory.managed().allocate(s.length.bytes).also { b ->
            s.forEach { b.writeByte(it.code.toByte()) }
            b.resetForRead()
        }

    private fun overwrite(
        b: ReadBuffer,
        with: Char,
        count: Int,
    ) {
        val w = b as com.ditchoom.buffer.WriteBuffer
        for (i in 0 until count) w.set(i, with.code.toByte())
    }

    @Test
    fun aCancelWithPartOfTheMessageOutFinishesItFromACopyAndTheCallerLeavesAtOnce() =
        runTest {
            val mine = text("abcdef")
            val write = async(start = CoroutineStart.UNDISPATCHED) { writer.write(mine) }
            sink.take(2)
            write.cancel()
            runCurrent()
            assertTrue(write.isCancelled && write.isCompleted, "the caller waited for a peer that may never read")
            assertEquals(0, sink.linkEnds, "a cancel ends no link")
            overwrite(mine, 'z', 6) // the caller's memory is its own again
            assertTrue(sink.parked, "the rest of the message still goes")
            sink.take(100)
            assertEquals("abcdef", sink.wire.toString(), "half a message reached the wire")
        }

    @Test
    fun aCancelWithNothingOutTakesTheWriteBackAndTheLinkGoesOn() =
        runTest {
            val write = async(start = CoroutineStart.UNDISPATCHED) { writer.write(text("abcdef")) }
            write.cancel()
            runCurrent()
            assertTrue(write.isCancelled && write.isCompleted)
            assertEquals(0, sink.linkEnds)
            assertTrue(!sink.parked, "nothing is owed: the queue went idle")
            val next = async(start = CoroutineStart.UNDISPATCHED) { writer.write(text("xy")) }
            sink.take(100)
            runCurrent()
            assertEquals(2, next.await())
            assertEquals("xy", sink.wire.toString(), "a message the caller took back reached the wire")
        }

    @Test
    fun aDeadlineThatPassesBeforeAnyByteLeftDoesNotEndTheLink() =
        runTest {
            val before = writer.giveUpsWithBytesOut
            val write = async(start = CoroutineStart.UNDISPATCHED) { runCatching { withTimeout(10) { writer.write(text("abcdef")) } } }
            advanceTimeBy(11)
            runCurrent()
            assertTrue(write.await().isFailure)
            assertEquals(before, writer.giveUpsWithBytesOut, "the caller would end a link nothing of the write left")
            assertEquals(0, sink.linkEnds)
            val next = async(start = CoroutineStart.UNDISPATCHED) { writer.write(text("xy")) }
            sink.take(100)
            runCurrent()
            assertEquals(2, next.await())
            assertEquals("xy", sink.wire.toString())
        }

    @Test
    fun aDeadlineThatPassesWithPartOfTheMessageOutEndsTheLink() =
        runTest {
            val before = writer.giveUpsWithBytesOut
            val write = async(start = CoroutineStart.UNDISPATCHED) { runCatching { withTimeout(10) { writer.write(text("abcdef")) } } }
            sink.take(2)
            advanceTimeBy(11)
            runCurrent()
            assertTrue(write.await().isFailure)
            assertNotEquals(before, writer.giveUpsWithBytesOut, "part of the message is out: the caller must end the link")
            assertEquals(1, sink.linkEnds)
        }

    @Test
    fun aWriteBehindOneInFlightThatExpiresWasNeverTouched() =
        runTest {
            async(start = CoroutineStart.UNDISPATCHED) { writer.write(text("abcd")) }
            val before = writer.giveUpsWithBytesOut
            val behind = async(start = CoroutineStart.UNDISPATCHED) { runCatching { withTimeout(10) { writer.write(text("efgh")) } } }
            advanceTimeBy(11)
            runCurrent()
            assertTrue(behind.await().isFailure)
            assertEquals(before, writer.giveUpsWithBytesOut)
            sink.take(100)
            assertEquals("abcd", sink.wire.toString(), "an expired write behind another reached the wire")
        }

    @Test
    fun aCancelledNowWriteWithPartOutLeavesAtOnceAndFinishesFromACopy() =
        runTest {
            val mine = text("abcdef")
            val now = writer.writeNow(mine)
            assertTrue(now is NowWrite)
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { now.await() }
            sink.take(2)
            waiting.cancel()
            runCurrent()
            assertTrue(waiting.isCancelled && waiting.isCompleted, "the caller waited for a peer that may never read")
            assertEquals(0, sink.linkEnds)
            overwrite(mine, 'z', 6)
            assertEquals(NotNow, writer.writeNow(text("x")), "the write is still in flight: its record is not free yet")
            sink.take(100)
            assertEquals("abcdef", sink.wire.toString())
            val again = writer.writeNow(text("gh"))
            assertTrue(again is NowWrite, "the record is free once the write is over")
            sink.take(100)
            assertEquals("abcdefgh", sink.wire.toString())
        }

    @Test
    fun aCancelledGroupWriteWithNothingOutIsTakenBackWhole() =
        runTest {
            val a = text("abc")
            val b = text("def")
            val write = async(start = CoroutineStart.UNDISPATCHED) { writer.writeGroup(listOf(a, b)) }
            write.cancel()
            runCurrent()
            assertTrue(write.isCancelled && write.isCompleted)
            overwrite(a, 'z', 3)
            overwrite(b, 'z', 3)
            async(start = CoroutineStart.UNDISPATCHED) { writer.write(text("next")) }
            sink.take(100)
            assertEquals("next", sink.wire.toString(), "a gathered message is one message: it goes whole or not at all")
        }
}
