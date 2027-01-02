@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.io.InternalIoApi::class, ExperimentalWasmJsInterop::class)

package com.ditchoom.webtransport

import com.ditchoom.http.Url
import com.ditchoom.outcome.End
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.WireCode
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlin.js.ExperimentalWasmJsInterop
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** How the browser session reports its end, driven by a scripted `closed` promise (no browser needed). */
class BrowserSessionEndWasmTest {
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
            assertEquals(
                1,
                assertIs<ShutdownReport.Clean.HandedOver>(session.close(), "a browser never sees an acknowledgement").connections,
            )
            assertEquals(end, session.awaitEnd(), "the end is told once")
        }

    @Test
    fun aLocalCloseIsOurClose() =
        onEventLoop {
            val session = BrowserWebTransportSession(closedPending(), "https://example.test/wt")
            assertEquals(
                1,
                assertIs<ShutdownReport.Clean.HandedOver>(
                    session.close(WebTransportAppErrorCode(3u), said("done")),
                    "a browser never sees an acknowledgement",
                ).connections,
            )
            val end = session.awaitEnd()
            assertTrue(end is End.WeClosed, "$end")
            assertEquals(3L, (end.code as WireCode).wire)
        }

    @Test
    fun thePagesDrainingAnswersAwaitDrain() =
        onEventLoop {
            val session = BrowserWebTransportSession(drainingWithProtocol("chat"), "https://example.test/wt")
            assertTrue(session.awaitDrain().fold({ true }, { false }))
            assertEquals(WebTransportProtocol.Chosen("chat"), session.protocol)
        }

    @Test
    fun aPageWithNoDrainAndNoProtocolSaysTheEndAndNone() =
        onEventLoop {
            val session = BrowserWebTransportSession(closedResolving(7, "bye"), "https://example.test/wt")
            assertEquals(session.awaitEnd(), session.awaitDrain().fold({ error("no drain was asked") }, { it }))
            assertEquals(WebTransportProtocol.None, session.protocol)
        }

    /** node has no `WebTransport`: the constructor throws, and that is an answer, not an exception. */
    @Test
    fun aRuntimeWithNoWebTransportIsAFailureNotAThrow() =
        onEventLoop {
            val failure =
                connectWebTransport(BrowserWebTransport(), Url.Https("https://example.test/")) { }.fold({ error("connected") }, { it })
            assertIs<SessionNotOpened.NotKnown.PlatformFailed>(failure)
        }
}

private fun onEventLoop(block: suspend () -> Unit): TestResult = recordedTest { withContext(Dispatchers.Default) { block() } }

private fun closedRejecting(): WebTransportJs = js("({ closed: Promise.reject(new Error('connection lost')), close: function () {} })")

private fun closedResolving(
    code: Int,
    reason: String,
): WebTransportJs = js("({ closed: Promise.resolve({ closeCode: code, reason: reason }), close: function () {} })")

private fun closedPending(): WebTransportJs = js("({ closed: new Promise(function () {}), close: function () {} })")

private fun drainingWithProtocol(name: String): WebTransportJs =
    js("({ closed: new Promise(function () {}), draining: Promise.resolve(), protocol: name, close: function () {} })")
