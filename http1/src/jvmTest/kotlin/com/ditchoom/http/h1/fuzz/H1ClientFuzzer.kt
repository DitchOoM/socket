package com.ditchoom.http.h1.fuzz

import com.ditchoom.http.h1.testkit.requestHead
import com.ditchoom.http.Method
import com.ditchoom.http.h1.ClientCase
import com.ditchoom.http.h1.requestHead
import com.ditchoom.http.h1.runCase

/**
 * Coverage-guided Jazzer target over the HTTP/1.1 client connection: the response parser, the framing decision, the
 * chunked decoder and the connection machine together, which is where a desync would live. Run it with the
 * `http1ClientFuzz` Gradle task; Jazzer is on that task's runtime classpath only, and the entry point takes the input as
 * a `byte[]` (converted once, never threaded further).
 *
 * The first input byte picks the request (GET, HEAD, POST with content, an upgrade, CONNECT) and a split offset; the
 * rest is what the server sends. Invariants: the machine never throws (every input ends in a typed outcome), keeps no
 * slice past the end (checked inside [runCase]), and gives one and the same outcome fed whole, cut at the chosen
 * offset, and one byte at a time. Any other `Throwable` is a finding.
 *
 * Intentionally not a `@Test`: reachable only through the Jazzer driver, which calls [fuzzerTestOneInput] in a loop.
 */
object H1ClientFuzzer {
    private const val INPUT_CAP = 2048

    private val requests =
        listOf(
            ClientCase("get", requestHead(Method.Get, "/", "Host" to "h"), ""),
            ClientCase("head", requestHead(Method.Head, "/", "Host" to "h"), ""),
            ClientCase("post", requestHead(Method.Post, "/", "Host" to "h"), "", content = listOf("ab", "c")),
            ClientCase("upgrade", requestHead(Method.Get, "/", "Host" to "h", "Upgrade" to "websocket"), "", upgrade = true),
            ClientCase("connect", requestHead(Method.Connect, "h:443", "Host" to "h:443"), "", upgrade = true),
        )

    @JvmStatic
    fun fuzzerTestOneInput(data: ByteArray) {
        if (data.isEmpty() || data.size > INPUT_CAP) return
        val pick = data[0].toInt() and 0xFF
        val template = requests[pick % requests.size]
        val response = String(CharArray(data.size - 1) { (data[it + 1].toInt() and 0xFF).toChar() })
        if (response.isEmpty()) return
        val case = ClientCase(template.name, template.request, response, template.content, template.settings, template.upgrade)
        val size = response.length
        val whole = runCase(case, intArrayOf(size))
        val k = 1 + (pick / requests.size) % size
        val cut = if (k < size) runCase(case, intArrayOf(k, size)) else whole
        if (cut != whole) throw SplitChangedOutcome("cut at $k", whole, cut)
        val each = runCase(case, IntArray(size) { it + 1 })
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
