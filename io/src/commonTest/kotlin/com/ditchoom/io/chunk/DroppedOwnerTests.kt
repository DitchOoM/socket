@file:OptIn(com.ditchoom.io.InternalIoApi::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A writer that waits its turn as the queue's owner and is cancelled: what queued behind it goes out, and the sink never gets a gather of no write. */
class DroppedOwnerTests {
    @Test
    fun aStagedMessageBehindItGoes() = dropped("headbody") { writeStaged(listOf(text("headbody")), Three) }

    @Test
    fun aGroupBehindItGoes() = dropped("ab") { writeGroup(listOf(text("a"), text("b"))) }

    @Test
    fun withNothingBehindItNothingGoes() = dropped("") { }

    private fun dropped(
        expected: String,
        behind: suspend PackingWriter.() -> Unit,
    ) = runTest {
        val sink = DeferringSink()
        val writer = PackingWriter(sink) { cont, result -> cont.resumeWith(result) }
        sink.writer = writer
        val owner = launch(start = CoroutineStart.UNDISPATCHED) { writer.write(text("owner")) }
        val next = launch(start = CoroutineStart.UNDISPATCHED) { writer.behind() }
        owner.cancel()
        runCurrent()
        assertEquals(expected, sink.wire.toString())
        assertTrue(sink.counts.none { it == 0 }, "a gather of no write: ${sink.counts}")
        assertTrue(next.isCompleted, "the write behind it was never told")
    }

    private class DeferringSink : GatherSink {
        lateinit var writer: PackingWriter
        val wire = StringBuilder()
        val counts = mutableListOf<Int>()

        override val start = GatherStart.AfterCallersTurn
        override val mayDefer = GatherStart.AfterCallersTurn
        override val cancelledCaller = CancelledCaller.WaitsForTheGather

        override fun takenCancelled() = error("nothing was out")

        override fun gather(
            first: PendingWrite,
            count: Int,
        ) {
            counts += count
            var taken = 0L
            var write = first
            for (i in 0 until count) {
                for (at in 0 until write.unsent) wire.append(write.buffer[write.unsentFrom + at].toInt().toChar())
                taken += write.unsent
                if (i + 1 < count) write = write.nextInBatch!!
            }
            check(counts.size < 50) { "gathers without an end: $counts" }
            writer.gatherDone(taken)
        }
    }

    private object Three : StagedPieces {
        override val bytes = 3

        override fun takes(buffer: ReadBuffer) = true

        override fun put(
            source: ReadBuffer,
            from: Int,
            length: Int,
        ): ReadBuffer = BufferFactory.managed().allocate(length.bytes).also { it.set(0, source, from, length) }
    }

    private companion object {
        fun text(s: String): ReadBuffer =
            BufferFactory.managed().allocate(s.length.bytes).also { b ->
                s.forEach { b.writeByte(it.code.toByte()) }
                b.resetForRead()
            }
    }
}
