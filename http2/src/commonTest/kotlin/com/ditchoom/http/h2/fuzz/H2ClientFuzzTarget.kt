package com.ditchoom.http.h2.fuzz

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import com.ditchoom.http.HeadLimits
import com.ditchoom.http.h2.HpackDecoder
import com.ditchoom.http.h2.buffer
import com.ditchoom.http.h2.replay
import com.ditchoom.http.h2.serverHello

/**
 * The fuzz target's body, common so every platform replays the corpus through it; the JVM entry point Jazzer drives is
 * `H2ClientFuzzer` (jvmTest), which delegates here.
 *
 * Coverage-guided Jazzer target over the HTTP/2 client connection: the frame reader, HPACK (decoder, dynamic table,
 * Huffman), flow control and the stream states together. Run it with the `http2ClientFuzz` Gradle task.
 *
 * The first input byte picks the mode and a split offset. Modes: the server's bytes after a valid SETTINGS exchange
 * (GET or POST open), the raw bytes from the first octet (GET), or one HPACK block decoded alone. Invariants: nothing
 * throws, every exchange ends exactly once, nothing stays kept, and the outcome is the same fed whole, cut at the
 * chosen offset, and one byte at a time. Any other `Throwable` is a finding.
 *
 * Intentionally not a `@Test`: the Jazzer driver (JVM) calls it in a loop; [H2CorpusTest] replays the corpus on every target.
 */
object H2ClientFuzzTarget {
    private const val INPUT_CAP = 4096
    private val decoder = HpackDecoder(4096, HeadLimits.Default, BufferFactory.managed())

    fun oneInput(data: ByteArray) {
        if (data.size < 2 || data.size > INPUT_CAP) return
        val pick = data[0].toInt() and 0xFF
        val rest = data.copyOfRange(1, data.size)
        when (pick % 4) {
            0, 1 -> invariant(serverHello + rest, pick, post = pick % 4 == 1)
            2 -> invariant(rest, pick, post = false)
            else -> {
                decoder.sizeLimit = 4096
                decoder.decode(buffer(rest), 0, rest.size, HpackDecoder.RAW)
            }
        }
    }

    private fun invariant(
        server: ByteArray,
        pick: Int,
        post: Boolean,
    ) {
        val size = server.size
        val whole = replay(server, intArrayOf(size), post)
        val k = 1 + (pick / 4) % size
        val cut = if (k < size) replay(server, intArrayOf(k, size), post) else whole
        if (cut != whole) throw SplitChangedOutcome("cut at $k", whole, cut)
        val each = replay(server, IntArray(size) { it + 1 }, post)
        if (each != whole) throw SplitChangedOutcome("byte by byte", whole, each)
    }
}

/** The same input gave two outcomes depending on where it was cut: a finding. */
class SplitChangedOutcome(
    val how: String,
    val whole: String,
    val split: String,
) : AssertionError() {
    override val message: String get() = "$how:\nwhole $whole\nsplit $split"
}
