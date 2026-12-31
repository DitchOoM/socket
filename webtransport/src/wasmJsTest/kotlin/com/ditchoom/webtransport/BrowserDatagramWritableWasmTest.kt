@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, ExperimentalWasmJsInterop::class)

package com.ditchoom.webtransport

import com.ditchoom.address.Port
import com.ditchoom.buffer.toReadBuffer
import com.ditchoom.io.datagram.DatagramSend
import com.ditchoom.testkit.flight.recordedTest
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.js.JsAny
import kotlin.test.Test
import kotlin.test.assertEquals

/** A datagram goes out whichever way a browser gives its writable. The page's `WebTransport` is a stand-in here with one of the two: no browser runs. */
class BrowserDatagramWritableWasmTest {
    private fun sends(shape: String) =
        recordedTest {
            val taken = datagramsTaken()
            val datagrams = BrowserDatagrams(standIn(shape, taken), Port(443))
            assertEquals<DatagramSend>(DatagramSend.Sent, datagrams.send("one".toReadBuffer()))
            assertEquals<DatagramSend>(DatagramSend.Sent, datagrams.send("two".toReadBuffer()))
            assertEquals(2, countOf(taken))
        }

    /** Chrome 158 and Firefox. */
    @Test
    fun overTheWritableAttribute() = sends("writable")

    /** The W3C's text and WebKit, which have no `writable`. */
    @Test
    fun overCreateWritable() = sends("createWritable")
}

private fun datagramsTaken(): JsAny = js("([])")

private fun countOf(taken: JsAny): Int = js("taken.length")

private fun standIn(
    shape: String,
    taken: JsAny,
): WebTransportJs =
    js(
        "(function () { var writable = { getWriter: function () { return { desiredSize: 1, " +
            "write: function (chunk) { taken.push(chunk); return Promise.resolve(); } }; } }; " +
            "var datagrams = { maxDatagramSize: 1000 }; if (shape === 'writable') datagrams.writable = writable; " +
            "else datagrams.createWritable = function () { return writable; }; return { datagrams: datagrams }; })()",
    )
