@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class)

package com.ditchoom.webtransport.interop

import com.ditchoom.io.ByteIn
import com.ditchoom.io.ByteOut
import com.ditchoom.io.readEach
import com.ditchoom.io.write
import com.ditchoom.outcome.End

private const val WRITE_BYTES = 10_000

/** 251 is prime, so a piece that is missing, twice there or out of place shows, whatever its size. */
private fun patternAt(index: Int): Byte = (index % 251).toByte()

/** Writes [count] bytes of the pattern; does not finish the stream. */
internal suspend fun ByteOut.writePattern(count: Int) {
    for (from in 0 until count step WRITE_BYTES) {
        write { for (i in from until minOf(from + WRITE_BYTES, count)) writeByte(patternAt(i)) }
            .fold({ }, { error("the write at byte $from failed: $it") })
    }
}

/** Reads to the end and says what came: how many bytes, how many of them are not the pattern's, and the end. [begun] is told with the first bytes, inside the read. */
internal suspend fun ByteIn.heard(begun: () -> Unit = {}): String {
    var count = 0
    var wrong = 0
    val end =
        readEach {
            if (count == 0) begun()
            while (remaining > 0) {
                if (readByte() != patternAt(count)) wrong++
                count++
            }
        }
    return describeHeard(count, wrong, end)
}

/** What [heard] answers for [count] bytes that arrived whole, with the stream's own end. */
internal fun heardWhole(count: Int): String = describeHeard(count, 0, End.PeerFinished)

private fun describeHeard(
    count: Int,
    wrong: Int,
    end: End,
) = "$count bytes, $wrong wrong, $end"
