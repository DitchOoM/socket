package com.ditchoom.http.h2

import com.ditchoom.buffer.readString
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits
import okhttp3.internal.http2.Hpack
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * This module's HPACK decoder against OkHttp's (okhttp3.internal.http2.Hpack, 5.3.2) on the hpack-test-case vectors:
 * both must decode every case to the same fields; then each decodes every case of every story, measured for bytes
 * allocated and time per block. Prints the numbers; asserts only correctness (the allocation bar is H2AllocationTest's).
 */
class HpackComparisonTest {
    private val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
    private val stories = HpackVectorTest.stories()
    private val big = HeadLimits.Default.withMaxHeadBytes((1 shl 20).bytes).withMaxFields(4096)
    private val wires: List<List<ReadBuffer>> = stories.map { (_, s) -> s.map { c -> buffer(c.wire) } }
    private val okWires: List<List<okio.ByteString>> = stories.map { (_, s) -> s.map { c -> okio.ByteString.of(*c.wire) } }
    private val maxTable: List<Int> = stories.map { (_, s) -> s.maxOf { it.tableSize } }
    private var sink = 0L

    @Test
    fun bothDecodeEveryCaseAlikeAndTheNumbersArePrinted() {
        for ((k, story) in stories.withIndex()) {
            val ours = HpackDecoder(1 shl 16, big, BufferFactory.managed())
            val source = okio.Buffer()
            val theirs = Hpack.Reader(source, maxTable[k], maxTable[k])
            for ((i, c) in story.second.withIndex()) {
                ours.sizeLimit = c.tableSize
                assertEquals(HpackDecoder.OK, ours.decode(buffer(c.wire), 0, c.wire.size, HpackDecoder.RAW))
                source.write(c.wire)
                theirs.readHeaders()
                val okFields = theirs.getAndResetHeaderList().map { it.name.utf8() to it.value.utf8() }
                val f = ours.fields
                val ourFields = List(f.size) { j -> f.name(j).text to f.value(j).let { v -> v.readString(v.remaining()) } }
                assertEquals(okFields, ourFields, "${story.first} case $i")
            }
        }
        val blocks = wires.sumOf { it.size }
        repeat(3) {
            ours()
            okhttp()
        }
        val ourRuns = LongArray(ROUNDS)
        val okRuns = LongArray(ROUNDS)
        val ourBytes = LongArray(ROUNDS)
        val okBytes = LongArray(ROUNDS)
        val id = Thread.currentThread().id
        for (r in 0 until ROUNDS) {
            // Interleaved rounds, so machine noise falls on both alike.
            var a = threads.getThreadAllocatedBytes(id)
            var t = System.nanoTime()
            ours()
            ourRuns[r] = System.nanoTime() - t
            ourBytes[r] = threads.getThreadAllocatedBytes(id) - a
            a = threads.getThreadAllocatedBytes(id)
            t = System.nanoTime()
            okhttp()
            okRuns[r] = System.nanoTime() - t
            okBytes[r] = threads.getThreadAllocatedBytes(id) - a
        }
        ourRuns.sort()
        okRuns.sort()
        println(
            "HPACK decode, $blocks blocks of ${stories.size} stories, $ROUNDS rounds (median; min..max):\n" +
                "  ours:   ${ourRuns[ROUNDS / 2] / blocks} ns/block (${ourRuns[0] / blocks}..${ourRuns[ROUNDS - 1] / blocks}), " +
                "${ourBytes.min() / blocks} B/block (one decoder for every story, emptied between them)\n" +
                "  okhttp: ${okRuns[ROUNDS / 2] / blocks} ns/block (${okRuns[0] / blocks}..${okRuns[ROUNDS - 1] / blocks}), " +
                "${okBytes.min() / blocks} B/block",
        )
        println("sink=$sink")
    }

    // One decoder, emptied between stories (each story is one connection's context).
    private fun ours() {
        for ((k, story) in wires.withIndex()) {
            val d = decoder
            d.reset()
            for ((i, w) in story.withIndex()) {
                d.decoder.sizeLimit = stories[k].second[i].tableSize
                d.decoder.decode(w, 0, w.limit(), HpackDecoder.RAW)
                sink += d.decoder.fields.size
            }
        }
    }

    private class Ours(
        val big: HeadLimits,
    ) {
        var decoder = HpackDecoder(1 shl 16, big, BufferFactory.managed())

        fun reset() {
            decoder.table.resize(0)
            decoder.sizeLimit = 1 shl 16
            decoder.table.resize(4096)
        }
    }

    private val decoder = Ours(big)

    private fun okhttp() {
        for ((k, story) in okWires.withIndex()) {
            val source = okio.Buffer()
            val reader = Hpack.Reader(source, maxTable[k], maxTable[k])
            for (w in story) {
                source.write(w)
                reader.readHeaders()
                sink += reader.getAndResetHeaderList().size
            }
        }
    }

    private companion object {
        const val ROUNDS = 15
    }
}
