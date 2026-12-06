package com.ditchoom.http.h1.fuzz

import com.ditchoom.http.h1.FUZZ_ANSWERS
import com.ditchoom.http.h1.fuzzAnswer
import com.ditchoom.http.h1.fuzzSettings
import com.ditchoom.http.h1.runServerCase
import com.ditchoom.http.h1.withoutContinue

/**
 * Coverage-guided Jazzer target over the HTTP/1.1 server connection: the request parser, the framing decision, the
 * chunked decoder and the connection machine together, which is where request smuggling would live. Run it with the
 * `http1ServerFuzz` Gradle task; Jazzer is on that task's runtime classpath only, and the entry point takes the input
 * as a `byte[]` (converted once, never threaded further).
 *
 * The first input byte picks how the server answers and a split offset; the rest is what the client sends.
 * Invariants: the machine never throws (every input ends in a typed outcome), keeps no slice past the end (checked
 * inside [runServerCase]), and gives one and the same outcome fed whole, cut at the chosen offset, and one byte at a
 * time (the interim 100 aside). Any other `Throwable` is a finding.
 *
 * Intentionally not a `@Test`: reachable only through the Jazzer driver, which calls [fuzzerTestOneInput] in a loop.
 */
object H1ServerFuzzer {
    private const val INPUT_CAP = 2048

    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) {
        if (data.isEmpty() || data.size > INPUT_CAP) return
        val pick = data[0].toInt() and 0xFF
        val answer = fuzzAnswer(pick % FUZZ_ANSWERS)
        val stream = String(CharArray(data.size - 1) { (data[it + 1].toInt() and 0xFF).toChar() })
        if (stream.isEmpty()) return
        val size = stream.length
        val whole = withoutContinue(runServerCase(stream, intArrayOf(size), fuzzSettings, answer))
        val k = 1 + (pick / FUZZ_ANSWERS) % size
        val cut = if (k < size) withoutContinue(runServerCase(stream, intArrayOf(k, size), fuzzSettings, answer)) else whole
        if (cut != whole) throw SplitChangedOutcome("cut at $k", whole, cut)
        val each = withoutContinue(runServerCase(stream, IntArray(size) { it + 1 }, fuzzSettings, answer))
        if (each != whole) throw SplitChangedOutcome("byte by byte", whole, each)
    }
}
