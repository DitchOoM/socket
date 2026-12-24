package com.ditchoom.io.chunk

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A channel that takes [takes] bytes per operation (the last number repeats), like a socket whose send buffer is nearly
 * full: every gather the writer hands it is one "operating-system call", written into [wire] in order, and a gather that
 * is only partly taken resumes at the exact byte. Deterministic: no thread, no timing.
 */
private class ShortWritingChannel(
    private val takes: List<Int>,
) : GatherSink {
    lateinit var writer: PackingWriter
    val wire = StringBuilder()

    /** Buffers and bytes named by each call. */
    val calls = mutableListOf<Pair<Int, Long>>()

    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        var from = first
        var n = count
        while (true) {
            var asked = 0L
            var w = from
            for (i in 0 until n) {
                asked += w.unsent
                if (i + 1 < n) w = w.nextInBatch!!
            }
            writer.tally.osCall(n, asked)
            calls += n to asked
            val take = minOf(asked, takes[minOf(calls.size - 1, takes.lastIndex)].toLong())
            var left = take
            w = from
            for (i in 0 until n) {
                val here = minOf(left, w.unsent.toLong()).toInt()
                for (k in 0 until here) {
                    wire.append(
                        w.buffer
                            .get(w.unsentFrom + k)
                            .toInt()
                            .toChar(),
                    )
                }
                left -= here
                if (i + 1 < n) w = w.nextInBatch!!
            }
            if (!writer.advance(take)) return
            from = writer.stagedFirst
            n = writer.stagedCount
        }
    }

    override fun takenCancelled() = Unit
}

private fun text(value: String): ReadBuffer =
    BufferFactory.managed().allocate(value.length.bytes).also { b ->
        value.forEach { b.writeByte(it.code.toByte()) }
        b.resetForRead()
    }

private class Refused : Exception()

@OptIn(ExperimentalCoroutinesApi::class)
class GroupWriteTests {
    private fun channelOf(
        vararg takes: Int,
        tally: WriteTally = WriteTally.Off,
    ): Pair<ShortWritingChannel, PackingWriter> {
        val channel = ShortWritingChannel(takes.toList())
        val writer = PackingWriter(channel, tally) { c, r -> c.resumeWith(r) }.also { channel.writer = it }
        return channel to writer
    }

    @Test
    fun aGroupIsOneOperationNamingEveryBuffer() =
        runTest {
            val tally = CountingTally()
            val (channel, writer) = channelOf(Int.MAX_VALUE, tally = tally)
            val written = writer.writeGroup(listOf(text("HEADER--"), text("body-body-body"), text("!")))
            assertEquals(23, written)
            assertEquals("HEADER--body-body-body!", channel.wire.toString())
            assertEquals(listOf(3 to 23L), channel.calls)
            val s = tally.snapshot()
            assertEquals(1, s.writeCalls)
            assertEquals(3, s.buffersWritten)
            assertEquals(1, s.osCalls)
            assertEquals(3, s.osBuffers)
            assertEquals(0, s.shortWrites)
        }

    @Test
    fun aShortWriteAtEveryByteOfTheGatherResumesAtTheExactByte() =
        runTest {
            val parts = listOf("AAA", "BBBBB", "C", "DD")
            val whole = parts.joinToString("")
            for (cut in 0..whole.length) {
                // The first operation takes `cut` bytes, whatever lies there (inside a buffer or exactly on a boundary), the next the rest.
                val (channel, writer) = channelOf(cut, Int.MAX_VALUE)
                assertEquals(whole.length, writer.writeGroup(parts.map(::text)), "cut $cut")
                assertEquals(whole, channel.wire.toString(), "cut $cut")
            }
        }

    @Test
    fun aChannelThatTakesOneByteAtATimeStillDeliversEverythingInOrder() =
        runTest {
            val tally = CountingTally()
            val (channel, writer) = channelOf(1, tally = tally)
            assertEquals(6, writer.writeGroup(listOf(text("ab"), text("cde"), text("f"))))
            assertEquals("abcdef", channel.wire.toString())
            assertEquals(6, channel.calls.size)
            assertEquals(5, tally.snapshot().shortWrites)
        }

    @Test
    fun emptyBuffersAreSkippedAndAGroupOfNothingWritesNothing() =
        runTest {
            val (channel, writer) = channelOf(Int.MAX_VALUE)
            assertEquals(0, writer.writeGroup(listOf(text(""), text(""))))
            assertEquals(2, writer.writeGroup(listOf(text(""), text("xy"), text(""))))
            assertEquals(3, writer.writeGroup(listOf(text("a"), text(""), text("bc"))))
            assertEquals("xyabc", channel.wire.toString())
            assertEquals(listOf(1 to 2L, 2 to 3L), channel.calls)
        }

    @Test
    fun aGroupPastTheVectorLimitGoesAsSeveralGathersInOrderAndCountsASplit() =
        runTest {
            val tally = CountingTally()
            val (channel, writer) = channelOf(Int.MAX_VALUE, tally = tally)
            val many = PackingWriter.MAX_BATCH + 5
            val expected = StringBuilder()
            val buffers =
                (0 until many).map {
                    val piece = (it % 10).toString()
                    expected.append(piece)
                    text(piece)
                }
            assertEquals(many, writer.writeGroup(buffers))
            assertEquals(expected.toString(), channel.wire.toString())
            assertEquals(listOf(PackingWriter.MAX_BATCH, 5), channel.calls.map { it.first })
            assertEquals(1, tally.snapshot().gathersSplit)
        }

    @Test
    fun aGroupStaysTogetherWhateverIsQueuedAroundIt() =
        runTest {
            val manual = HoldingChannel()
            val writer = PackingWriter(manual) { c, r -> c.resumeWith(r) }.also { manual.writer = it }
            val lone = async(start = CoroutineStart.UNDISPATCHED) { writer.write(text("1")) }
            val before = async(start = CoroutineStart.UNDISPATCHED) { writer.write(text("2")) }
            val group = async(start = CoroutineStart.UNDISPATCHED) { writer.writeGroup(listOf(text("g1"), text("g2"), text("g3"))) }
            val after = async(start = CoroutineStart.UNDISPATCHED) { writer.write(text("4")) }
            assertEquals(listOf("1"), manual.gathers[0])
            manual.complete()
            // What queued while the first gather was in flight leaves together, the group's buffers adjacent and in order.
            assertEquals(listOf("2", "g1", "g2", "g3", "4"), manual.gathers[1])
            manual.complete()
            assertEquals(1, lone.await())
            assertEquals(1, before.await())
            assertEquals(6, group.await())
            assertEquals(1, after.await())
        }

    @Test
    fun theCallerWaitsForTheWholeGroupNotItsFirstBuffer() =
        runTest {
            val manual = HoldingChannel()
            val writer = PackingWriter(manual) { c, r -> c.resumeWith(r) }.also { manual.writer = it }
            val group = async(start = CoroutineStart.UNDISPATCHED) { writer.writeGroup(listOf(text("abc"), text("def"))) }
            manual.complete(written = 3) // exactly the first buffer
            runCurrent()
            assertTrue(!group.isCompleted)
            manual.complete(written = 2)
            runCurrent()
            assertTrue(!group.isCompleted)
            manual.complete()
            assertEquals(6, group.await())
            assertEquals(listOf(listOf("abc", "def"), listOf("def"), listOf("f")), manual.gathers)
        }

    @Test
    fun aFailedGatherFailsTheGroupsCallerOnce() =
        runTest {
            val manual = HoldingChannel()
            val writer = PackingWriter(manual) { c, r -> c.resumeWith(r) }.also { manual.writer = it }
            val group = async(start = CoroutineStart.UNDISPATCHED) { runCatching { writer.writeGroup(listOf(text("ab"), text("cd"))) } }
            manual.fail(Refused())
            assertTrue(group.await().exceptionOrNull() is Refused)
            // A closed writer refuses a later group the same way.
            writer.close(Refused())
            assertFailsWith<Refused> { writer.writeGroup(listOf(text("x"), text("y"))) }
        }

    @Test
    fun aCancelledGroupStillQueuedIsSkippedWithItsBytesUntouched() =
        runTest {
            val manual = HoldingChannel()
            val writer = PackingWriter(manual) { c, r -> c.resumeWith(r) }.also { manual.writer = it }
            val first = async(start = CoroutineStart.UNDISPATCHED) { writer.write(text("1")) }
            val group = async(start = CoroutineStart.UNDISPATCHED) { writer.writeGroup(listOf(text("g1"), text("g2"))) }
            val after = async(start = CoroutineStart.UNDISPATCHED) { writer.write(text("3")) }
            group.cancel()
            runCurrent()
            manual.complete()
            assertEquals(listOf(listOf("1"), listOf("3")), manual.gathers)
            manual.complete()
            assertEquals(1, first.await())
            assertEquals(1, after.await())
        }

    @Test
    fun aWriteTallyThatIsOffCostsNothingAndCountsNothing() {
        // Off is one shared object whose calls are empty: a writer built with no tally answers with it.
        val (_, writer) = channelOf(Int.MAX_VALUE)
        assertTrue(writer.tally === WriteTally.Off)
    }
}

/** A channel the test completes by hand, to choose what queues around a gather. */
private class HoldingChannel : GatherSink {
    lateinit var writer: PackingWriter
    val gathers = mutableListOf<List<String>>()
    private var first: PendingWrite? = null
    private var count = 0

    override fun gather(
        first: PendingWrite,
        count: Int,
    ) {
        this.first = first
        this.count = count
        val seen = ArrayList<String>(count)
        var w: PendingWrite? = first
        repeat(count) {
            val at = w!!
            val b = StringBuilder()
            for (i in at.unsentFrom until at.unsentFrom + at.unsent) {
                b.append(
                    at.buffer
                        .get(i)
                        .toInt()
                        .toChar(),
                )
            }
            seen += b.toString()
            w = at.nextInBatch
        }
        gathers += seen
        writer.gatherCopied()
    }

    override fun takenCancelled() = Unit

    fun complete(written: Long = Long.MAX_VALUE) {
        val f = first!!
        first = null
        var all = 0L
        var w: PendingWrite? = f
        repeat(count) {
            all += w!!.unsent
            w = w!!.nextInBatch
        }
        writer.gatherDone(minOf(written, all))
    }

    fun fail(cause: Throwable) {
        first = null
        writer.gatherFailed(cause)
    }
}
