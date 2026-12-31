@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * What a reset or a stop hands the page: a `WebTransportError` with the application's code, in both shapes browsers have for its constructor:
 * the W3C's `(message, options)` and Chrome's one dictionary, which throws a `TypeError` for the other.
 */
class BrowserResetReasonJsTest {
    private fun carried(
        make: (dynamic) -> Unit,
        expected: Map<String, Double>,
    ) = recordedTest {
        for ((shape, code) in expected) {
            withErrorShape(shape) {
                val seen = seenReasons()
                make(seen)
                assertEquals(code, codeOf(seen), shape)
            }
        }
    }

    @Test
    fun aResetCarriesItsCode() =
        carried({ BrowserSendStream(abortedWriter(it)).reset(WebTransportAppErrorCode(7u)) }, mapOf("w3c" to 7.0, "chrome" to 7.0))

    @Test
    fun aStopCarriesItsCode() =
        carried({ BrowserReceiveStream(cancelledReader(it)).stop(WebTransportAppErrorCode(7u)) }, mapOf("w3c" to 7.0, "chrome" to 7.0))

    /** Past a signed 32-bit number: whole for the W3C's constructor, and as much as Chrome's older one takes. */
    @Test
    fun aLargeCodeIsCarriedAsFarAsTheConstructorTakesIt() =
        carried(
            { BrowserSendStream(abortedWriter(it)).reset(WebTransportAppErrorCode(0xC0DE0007u)) },
            mapOf("w3c" to 0xC0DE0007u.toDouble(), "chrome" to 255.0),
        )
}

/** Runs [block] with the page's `WebTransportError` replaced by one with the W3C's constructor, or with Chrome's. */
private suspend fun withErrorShape(
    shape: String,
    block: suspend () -> Unit,
) {
    val before = replaceErrorConstructor(shape)
    try {
        block()
    } finally {
        restoreErrorConstructor(before)
    }
}

private fun replaceErrorConstructor(shape: String): dynamic =
    js(
        "(function () { var before = globalThis.WebTransportError; globalThis.WebTransportError = shape === 'w3c' " +
            "? function (message, options) { this.message = String(message); this.streamErrorCode = (options || {}).streamErrorCode; } " +
            ": function (init) { if (init !== undefined && typeof init !== 'object') throw new TypeError('not a WebTransportErrorInit'); " +
            "this.streamErrorCode = Math.min(255, (init || {}).streamErrorCode); }; return before; })()",
    )

private fun restoreErrorConstructor(before: dynamic) {
    js("globalThis.WebTransportError = before")
}

private fun seenReasons(): dynamic = js("([])")

/** The code of the one reason in [seen]; NaN when there is none. */
private fun codeOf(seen: dynamic): Double =
    js("(seen.length === 1 && seen[0] ? Number(seen[0].streamErrorCode) : NaN)").unsafeCast<Double>()

private fun abortedWriter(seen: dynamic): WritableStreamDefaultWriterJs =
    js("({ abort: function (reason) { seen.push(reason); return Promise.resolve(); } })").unsafeCast<WritableStreamDefaultWriterJs>()

private fun cancelledReader(seen: dynamic): ReadableStreamDefaultReaderJs =
    js("({ cancel: function (reason) { seen.push(reason); return Promise.resolve(); } })").unsafeCast<ReadableStreamDefaultReaderJs>()
