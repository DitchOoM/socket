package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.managed
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/**
 * The platform dial of [WebSocket.connect], on Node with a scripted global `WebSocket` that never opens: a dial that times out, or
 * is cancelled, closes the platform socket it made. No browser is involved; what stays unproven is the real browser's behaviour.
 */
class BrowserDialCancelTest {
    private fun install(): dynamic {
        val fake: dynamic = js("({ made: 0, closed: 0 })")
        js(
            "(function (f) { globalThis.WebSocket = function (u, p) { f.made++; this.close = function () { f.closed++ }; this.send = function () {} } })",
        )(fake)
        return fake
    }

    @Test
    fun aDialThatTimesOutClosesThePlatformSocket() =
        runTest {
            val fake = install()
            WebSocket.connect(WsRequest("example.com", "/").withHandshakeWithin(2.seconds), WsScheme.Plain, BufferFactory.managed()) { }
            assertEquals(1, fake.made as Int)
            assertEquals(1, fake.closed as Int, "the platform socket of a dial that timed out was left open")
        }
}
