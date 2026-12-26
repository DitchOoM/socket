package com.ditchoom.http.h3

import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.testshared.FixtureBuffers
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * What RFC 9204 §2.2.3 asks of a decoder: a reference to an entry at or beyond the section's Required Insert Count, or to
 * one evicted, is `QPACK_DECOMPRESSION_FAILED`; a Required Insert Count above what the references need is allowed (§2.2.3
 * says a decoder MAY treat it as an error, and we take it). The sections are built here byte by byte, and judged by a
 * window: the entries a section may reference are those from the oldest live to the Required Insert Count.
 */
class QpackDecoderRfcTests {
    /** wasm's linear memory is not garbage collected: the buffers the fixtures took go back when each test is over. */
    @AfterTest
    fun giveBackFixtureBuffers() = FixtureBuffers.releaseAll()

    private val maxCapacity = 4096L

    private fun decoderWith(
        inserted: Int,
        capacity: Long = maxCapacity,
        maxBlocked: Long = 100,
    ): QpackDecoder {
        val decoder = QpackDecoder(maxCapacity, maxBlockedStreams = maxBlocked)
        decoder.receive(QpackEncoderInstruction.SetCapacity(capacity))
        for (i in 0 until inserted) decoder.receive(QpackEncoderInstruction.InsertWithLiteralName("x-$i", "v"))
        return decoder
    }

    private fun varint(
        out: MutableList<Byte>,
        flags: Int,
        prefix: Int,
        value: Long,
    ) {
        val mask = (1 shl prefix) - 1
        if (value < mask) {
            out += (flags or value.toInt()).toByte()
            return
        }
        out += (flags or mask).toByte()
        var rest = value - mask
        while (rest >= 0x80) {
            out += ((rest and 0x7F) or 0x80).toByte()
            rest = rest shr 7
        }
        out += rest.toByte()
    }

    /** A line of a field section: where it points. */
    private sealed interface Line {
        /** Indexed, relative to Base. */
        data class Relative(
            val index: Long,
        ) : Line

        /** Indexed with a post-Base index. */
        data class PostBase(
            val index: Long,
        ) : Line

        /** Literal, its name from the dynamic table relative to Base. */
        data class NameRelative(
            val index: Long,
        ) : Line

        /** Literal, its name from a post-Base entry. */
        data class NamePostBase(
            val index: Long,
        ) : Line

        fun absolute(base: Long): Long =
            when (this) {
                is Relative -> base - 1 - index
                is PostBase -> base + index
                is NameRelative -> base - 1 - index
                is NamePostBase -> base + index
            }
    }

    private fun section(
        requiredInsertCount: Long,
        base: Long,
        lines: List<Line>,
    ): PlatformBuffer {
        val out = mutableListOf<Byte>()
        val ranges = 2 * (maxCapacity / 32)
        varint(out, 0, 8, if (requiredInsertCount == 0L) 0 else requiredInsertCount % ranges + 1)
        if (base >=
            requiredInsertCount
        ) {
            varint(out, 0, 7, base - requiredInsertCount)
        } else {
            varint(out, 0x80, 7, requiredInsertCount - base - 1)
        }
        for (line in lines) {
            when (line) {
                is Line.Relative -> varint(out, 0x80, 6, line.index)
                is Line.PostBase -> varint(out, 0x10, 4, line.index)
                is Line.NameRelative -> {
                    varint(out, 0x40, 4, line.index)
                    out += 1
                    out += 'v'.code.toByte()
                }
                is Line.NamePostBase -> {
                    varint(out, 0x00, 3, line.index)
                    out += 1
                    out += 'v'.code.toByte()
                }
            }
        }
        val buffer = FixtureBuffers.allocate(out.size.bytes)
        for (b in out) buffer.writeByte(b)
        buffer.resetForRead()
        return buffer
    }

    private fun read(
        decoder: QpackDecoder,
        requiredInsertCount: Long,
        base: Long,
        vararg lines: Line,
    ): String =
        try {
            when (val read = decoder.read(section(requiredInsertCount, base, lines.toList()), null)) {
                is QpackSectionRead.Fields -> read.fields.joinToString(",") { it.name }
                is QpackSectionRead.Blocked -> "blocked"
                is QpackSectionRead.TooLarge -> "too large"
            }
        } catch (e: Http3StreamException) {
            assertIs<Http3Violation.Qpack.QpackDecompressionFailed>(e.violation)
            "failed"
        }

    // --- exact sequences ----------------------------------------------------------------------------------------------

    @Test
    fun aReferenceBelowTheRequiredInsertCountIsRead() {
        val decoder = decoderWith(3)
        assertEquals("x-2", read(decoder, 3, 3, Line.Relative(0)))
        assertEquals("x-0", read(decoder, 3, 3, Line.Relative(2)))
        assertEquals("x-1,x-2", read(decoder, 3, 2, Line.Relative(0), Line.PostBase(0)))
    }

    @Test
    fun aReferenceAtTheRequiredInsertCountFails() {
        val decoder = decoderWith(3)
        // Required Insert Count 1, Base 3: entry 2 is newer than the section says it needs (it is in the table, which is the bug).
        assertEquals("failed", read(decoder, 1, 3, Line.Relative(0)))
        // Required Insert Count 2, Base 3: entries 0 and 1 are the ones it may use.
        assertEquals("x-1", read(decoder, 2, 3, Line.Relative(1)))
        assertEquals("failed", read(decoder, 2, 3, Line.Relative(0)))
    }

    @Test
    fun aPostBaseReferenceAtOrBeyondTheRequiredInsertCountFails() {
        val decoder = decoderWith(4)
        // Base 1, Required Insert Count 3: post-Base index 0 is entry 1, 1 is entry 2, 2 is entry 3.
        assertEquals("x-1", read(decoder, 3, 1, Line.PostBase(0)))
        assertEquals("x-2", read(decoder, 3, 1, Line.PostBase(1)))
        assertEquals("failed", read(decoder, 3, 1, Line.PostBase(2)))
        // A literal's post-Base name reference is the same.
        assertEquals("x-2", read(decoder, 3, 1, Line.NamePostBase(1)))
        assertEquals("failed", read(decoder, 3, 1, Line.NamePostBase(2)))
        // And a literal's name relative to Base.
        assertEquals("x-1", read(decoder, 2, 2, Line.NameRelative(0)))
        assertEquals("failed", read(decoder, 1, 2, Line.NameRelative(0)))
    }

    @Test
    fun aBlockedSectionIsHeldToItsRequiredInsertCountWhenItIsRead() {
        val decoder = decoderWith(3)
        val waited = section(4, 4, listOf(Line.Relative(0)))
        val blocked = decoder.read(waited, null)
        assertIs<QpackSectionRead.Blocked>(blocked)
        // Two more arrive: entry 3 is what the section needs, entry 4 is beyond it.
        decoder.receive(QpackEncoderInstruction.InsertWithLiteralName("x-3", "v"))
        decoder.receive(QpackEncoderInstruction.InsertWithLiteralName("x-4", "v"))
        decoder.unblocked()
        assertEquals(listOf("x-3"), assertIs<QpackSectionRead.Fields>(decoder.resume(blocked, waited, null)).fields.map { it.name })

        // Entry 4 is in the table now; a section that needs 4 insertions does not get to read the fifth.
        assertEquals("failed", read(decoder, 4, 5, Line.Relative(0)))
    }

    @Test
    fun anEvictedEntryStillFails() {
        // 200 octets hold five entries of 36: of eight inserted, 0 to 2 are gone.
        val decoder = decoderWith(8, capacity = 200)
        assertEquals("failed", read(decoder, 8, 8, Line.Relative(5)))
        assertEquals("x-3", read(decoder, 8, 8, Line.Relative(4)))
    }

    @Test
    fun aRequiredInsertCountAboveWhatTheReferencesNeedIsTaken() {
        val decoder = decoderWith(3)
        assertEquals("x-0", read(decoder, 3, 3, Line.Relative(2)))
        assertEquals("", read(decoder, 3, 3))
        assertEquals("x-1", read(decoder, 3, 3, Line.Relative(1)))
    }

    // --- against the rule, at random ---------------------------------------------------------------------------------

    @Test
    fun randomSectionsAreTakenExactlyWhenTheirReferencesAreInTheWindow() {
        var taken = 0
        var failedAtOrBeyond = 0
        var failedEvicted = 0
        var failedBoth = 0
        for (seed in 0 until SEEDS) {
            val random = Random(seed)
            val inserted = random.nextInt(0, 12)
            val capacity = longArrayOf(4096, 200, 120)[random.nextInt(3)]
            val decoder = decoderWith(inserted, capacity)
            val oldestLive = if (inserted == 0) 0 else maxOf(0, inserted - (capacity / 36).toInt())
            repeat(40) {
                val required = random.nextLong(0, inserted + 1L)
                val base = random.nextLong(0, inserted + 3L)
                val lines =
                    List(random.nextInt(0, 4)) {
                        val index = random.nextLong(0, 14)
                        when (random.nextInt(4)) {
                            0 -> Line.Relative(index)
                            1 -> Line.PostBase(index)
                            2 -> Line.NameRelative(index)
                            else -> Line.NamePostBase(index)
                        }
                    }
                // A Required Insert Count of 0 is a section with no dynamic references, which the lines may not break.
                val absolutes = lines.map { it.absolute(base) }
                val atOrBeyond = absolutes.any { it >= required }
                val evicted = absolutes.any { it < oldestLive }
                val expected = if (atOrBeyond || evicted) "failed" else lines.joinToString(",") { "x-${it.absolute(base)}" }
                if (base < 0) return@repeat
                assertEquals(
                    expected,
                    read(decoder, required, base, *lines.toTypedArray()),
                    "seed $seed: RIC $required, base $base, $lines, window $oldestLive..$required",
                )
                when {
                    atOrBeyond && evicted -> failedBoth++
                    atOrBeyond -> failedAtOrBeyond++
                    evicted -> failedEvicted++
                    else -> taken++
                }
            }
        }
        assertTrue(
            taken > 500 && failedAtOrBeyond > 500 && failedEvicted > 100,
            "taken $taken, at or beyond $failedAtOrBeyond, evicted $failedEvicted, both $failedBoth",
        )
    }

    private companion object {
        const val SEEDS = 300
    }
}
