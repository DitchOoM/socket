package com.ditchoom.io.testkit.contract

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.readText
import com.ditchoom.io.ByteIn
import com.ditchoom.io.Lent
import com.ditchoom.io.read
import com.ditchoom.outcome.End
import kotlin.test.assertEquals
import kotlin.test.assertSame

/**
 * What every [ByteIn] does with the bytes a block leaves: they are the next read's, once and in order, however the block took the others (a
 * value, a piece of text, a skip, a buffer's position behind what it passed on, as `copy` does) and also when it threw.
 *
 * [BidiStreamContract] runs it for a stream. For any other source a test calls the row with one whose peer sent [text] and finished.
 */
class ByteInContract(
    private val from: ByteIn,
) {
    /** Reads all of [text] to its end, taking a part each time, in each way in turn. */
    suspend fun whatABlockLeavesIsTheNextReads(text: String) {
        val got = StringBuilder()
        var turn = 0
        while (true) {
            val way = Part.entries[turn++ % Part.entries.size]
            val read =
                try {
                    from.read { take(way, text, got) }
                } catch (_: LeftInTheMiddle) {
                    continue
                }
            val why = read.fold({ null }, { it }) ?: continue
            assertSame(End.PeerFinished, why, "how the source ended after ${got.length} bytes")
            break
        }
        assertEquals(text.length, got.length, "bytes read")
        assertEquals(text, got.toString())
    }

    private enum class Part { Bytes, Text, Skipped, Moved, Thrown, Copied, All }

    private class LeftInTheMiddle : Exception()

    private fun Lent.take(
        way: Part,
        text: String,
        got: StringBuilder,
    ) {
        val some = minOf(remaining, SOME)
        when (way) {
            Part.Bytes -> repeat(some) { got.append(readByte().toInt().toChar()) }
            Part.Text -> got.append(readString(some))
            Part.Skipped -> {
                skip(some)
                got.append(text, got.length, minOf(got.length + some, text.length))
            }
            Part.Moved -> {
                val bytes = unguarded()
                val limit = bytes.limit()
                bytes.setLimit(bytes.position() + some)
                got.append(bytes.readText(some))
                bytes.setLimit(limit)
            }
            Part.Thrown -> {
                got.append(readString(some))
                throw LeftInTheMiddle()
            }
            Part.Copied -> {
                val into = BufferFactory.managed().allocate(some.bytes)
                val count = readInto(into)
                into.resetForRead()
                got.append(into.readText(count))
            }
            Part.All -> got.append(readString())
        }
    }

    private companion object {
        /** A prime, so the parts of one lap end at other places than a chunk does. */
        const val SOME = 13
    }
}
