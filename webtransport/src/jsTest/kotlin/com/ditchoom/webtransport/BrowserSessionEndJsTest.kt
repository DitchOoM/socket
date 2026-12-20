@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.outcome.End
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.WireCode
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** How the browser session reports its end, driven by a scripted `closed` promise (no browser needed). */
class BrowserSessionEndJsTest {
    @Test
    fun aRejectedClosedIsALostConnectionNotACleanClose() =
        onEventLoop {
            val session = BrowserWebTransportSession(closedRejecting(), "https://example.test/wt")
            val end = session.awaitEnd()
            assertTrue(end is End.Lost, "a connection the browser lost is not a close: $end")
        }

    @Test
    fun aResolvedClosedIsThePeersCloseWithItsCodeAndReason() =
        onEventLoop {
            val session = BrowserWebTransportSession(closedResolving(7, "bye"), "https://example.test/wt")
            val end = session.awaitEnd()
            assertTrue(end is End.PeerClosed, "$end")
            assertEquals(7L, (end.code as WireCode).wire)
            assertEquals(PeerReason.of("bye").toString(), end.reason.toString())
            assertEquals(WebTransportCloseInfo(7u, "bye"), session.awaitClosed())
        }

    @Test
    fun aLocalCloseIsOurClose() =
        onEventLoop {
            val session = BrowserWebTransportSession(closedPending(), "https://example.test/wt")
            session.close(3u, "done")
            val end = session.awaitEnd()
            assertTrue(end is End.WeClosed, "$end")
            assertEquals(3L, (end.code as WireCode).wire)
        }
}

private fun onEventLoop(block: suspend () -> Unit): TestResult = recordedTest { withContext(Dispatchers.Default) { block() } }

private fun closedRejecting(): WebTransport =
    js("({ closed: Promise.reject(new Error('connection lost')), close: function () {} })").unsafeCast<WebTransport>()

private fun closedResolving(
    code: Int,
    reason: String,
): WebTransport = js("({ closed: Promise.resolve({ closeCode: code, reason: reason }), close: function () {} })").unsafeCast<WebTransport>()

private fun closedPending(): WebTransport =
    js("({ closed: new Promise(function () {}), close: function () {} })").unsafeCast<WebTransport>()
