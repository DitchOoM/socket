package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.codec.Encoder
import com.ditchoom.buffer.codec.WireSize
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeBytes
import com.ditchoom.buffer.writeText
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.quic.quiche.core.stream.WriteEnd
import com.ditchoom.quic.quiche.core.testing.HandClock
import java.io.File
import java.lang.management.ManagementFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * The placement alone, with no connection: one [StreamOutbox] per round, values placed on
 * the caller's thread, the queue drained (untimed) whenever it refuses or passes 48 KiB, as quiche taking it would.
 * Skipped unless `A6_BENCH=micro` (or `all`). The first [WARMUP] rounds are discarded.
 * Reports ns and caller bytes per placed value, and checks every value's bytes reached the drain.
 */
class A6PlaceMicroBench {
    @Test
    fun placement() {
        val which = System.getenv("A6_BENCH")
        if (which != "micro" && which != "all") return
        val out = StringBuilder()
        for (case in cases()) {
            val samples = ArrayList<DoubleArray>()
            repeat(WARMUP + rounds()) { round ->
                val sample = round(case)
                if (round >= WARMUP) samples += sample
            }
            out.appendLine("[a6micro] ${case.name}")
            out.appendLine("[a6micro]   ns/value ${spread(samples.map { it[0] })} | caller B/value ${spread(samples.map { it[1] })}")
        }
        println(out)
        File("build/a6-bench").mkdirs()
        File("build/a6-bench/micro.txt").writeText(out.toString())
    }

    private fun round(case: Case): DoubleArray {
        val outbox = StreamOutbox(TestOutboxHost(), QuicStreamId(0), SenderGate(HandClock().clocks()))
        val threads = ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val self = Thread.currentThread().id
        var placed = 0
        var ns = 0L
        var bytes = 0L
        var drained = 0L
        try {
            while (placed < case.values) {
                val allocatedBefore = threads.getThreadAllocatedBytes(self)
                val began = System.nanoTime()
                var refused = false
                while (placed < case.values && outbox.queued() < BATCH && !refused) {
                    when (outbox.place(case.value(placed), case.encoder, WriteEnd.More)) {
                        Queued.All -> placed++
                        else -> refused = true
                    }
                }
                ns += System.nanoTime() - began
                bytes += threads.getThreadAllocatedBytes(self) - allocatedBefore
                drained += drain(outbox)
            }
        } finally {
            outbox.letGo()
        }
        if (drained !=
            case.wire * case.values / case.cycle
        ) {
            fail("${case.name}: drained $drained, not ${case.wire * case.values / case.cycle}")
        }
        return doubleArrayOf(ns.toDouble() / placed, bytes.toDouble() / placed)
    }

    /** quiche taking every byte that waits, unread. */
    private fun drain(outbox: StreamOutbox): Long {
        assertEquals(GateEntry.In, outbox.loopEnters())
        var taken = 0L
        try {
            while (true) {
                val piece = outbox.headPiece()
                if (piece == 0) break
                outbox.handed(piece)
                taken += piece
            }
        } finally {
            outbox.loopLeaves()
        }
        return taken
    }

    private class Case(
        val name: String,
        val values: Int,
        private val all: List<Any>,
        val encoder: Encoder<Any>,
    ) {
        val cycle = all.size

        /** The bytes one cycle of the values takes on the wire. */
        val wire: Long =
            all.sumOf { value ->
                val heap = BufferFactory.managed().allocate((1 shl 20).bytes)
                encoder.encode(heap, value, EncodeContext.Empty)
                heap.position().toLong()
            }

        fun value(i: Int): Any = all[i % all.size]
    }

    private fun cases(): List<Case> {
        val small = (16..64 step 8).map { payload(it - 1) }
        val near = listOf(5 * KIB, 7 * KIB, 9 * KIB).map { payload(it) }
        val text = listOf(6 * KIB, 7 * KIB, 8 * KIB).map { "aé€𝄞".repeat(it / 10) }
        return listOf(
            Case("small 16-64 B, BackPatch", 2_100_000, small, BytesFrame(stated = false)),
            Case("near room 5/7/9 KiB, BackPatch", 30_000, near, BytesFrame(stated = false)),
            Case("near room 5/7/9 KiB, Exact", 30_000, near, BytesFrame(stated = true)),
            Case("near room UTF-8 6/7/8 KiB, patched", 30_000, text, TextFrame),
            Case("4 KiB, BackPatch", 60_000, listOf(payload(4 * KIB)), BytesFrame(stated = false)),
            Case("64 KiB bulk, BackPatch", 3_000, listOf(payload(64 * KIB)), BytesFrame(stated = false)),
        )
    }

    /** A QUIC varint length, then the payload's bytes: its size [stated] exactly, or found by encoding. */
    private class BytesFrame(
        private val stated: Boolean,
    ) : Encoder<Any> {
        override fun encode(
            buffer: WriteBuffer,
            value: Any,
            context: EncodeContext,
        ) {
            val bytes = value as ByteArray
            when {
                bytes.size < 64 -> buffer.writeByte(bytes.size.toByte())
                bytes.size < 16_384 -> buffer.writeShort((0x4000 or bytes.size).toShort())
                else -> buffer.writeInt(0x80000000.toInt() or bytes.size)
            }
            buffer.writeBytes(bytes)
        }

        override fun wireSize(
            value: Any,
            context: EncodeContext,
        ): WireSize {
            val size = (value as ByteArray).size
            val head =
                if (size < 64) {
                    1
                } else if (size < 16_384) {
                    2
                } else {
                    4
                }
            return if (stated) WireSize.exact((head + size).bytes) else WireSize.atLeast(ByteCount.ZERO)
        }
    }

    /** A four-byte length placeholder, the UTF-8 text, then the length patched in. */
    private object TextFrame : Encoder<Any> {
        override fun encode(
            buffer: WriteBuffer,
            value: Any,
            context: EncodeContext,
        ) {
            val start = buffer.position()
            buffer.writeInt(0)
            buffer.writeText(value as String)
            val end = buffer.position()
            buffer.position(start)
            buffer.writeInt(end - start - Int.SIZE_BYTES)
            buffer.position(end)
        }

        override fun wireSize(
            value: Any,
            context: EncodeContext,
        ): WireSize = WireSize.atLeast(ByteCount.ZERO)
    }

    private companion object {
        const val KIB = 1024
        const val BATCH = 48 * KIB
        const val WARMUP = 3

        fun rounds(): Int = System.getenv("A6_ROUNDS")?.toIntOrNull() ?: 9

        fun payload(size: Int): ByteArray = ByteArray(size) { (it * 7 + 3).toByte() }

        fun median(of: List<Double>): Double = of.sorted()[of.size / 2]

        fun spread(of: List<Double>): String {
            val sorted = of.sorted()
            return "%.1f [%.1f-%.1f]".format(sorted[sorted.size / 2], sorted.first(), sorted.last())
        }
    }
}
