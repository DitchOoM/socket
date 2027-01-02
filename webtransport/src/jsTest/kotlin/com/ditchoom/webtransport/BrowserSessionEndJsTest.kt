@file:OptIn(
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
)

package com.ditchoom.webtransport

import com.ditchoom.http.Url
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.outcome.WireCode
import com.ditchoom.outcome.getOrElse
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds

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

    /** The page's close cuts its streams, so a close in order first waits for the finishes the page has not answered. */
    @Test
    fun aCloseWaitsForAFinishThePageHasNotAnswered() =
        onEventLoop {
            coroutineScope {
                val page = finishingWhenTold()
                val session = BrowserWebTransportSession(page, "https://example.test/wt")
                val stream = session.openUni().getOrElse { fail("no stream: $it") }
                val finishing = async(start = CoroutineStart.UNDISPATCHED) { stream.closeWrite() }
                val closing = async(start = CoroutineStart.UNDISPATCHED) { session.close(WebTransportAppErrorCode(3u), said("done")) }
                acknowledge(page)
                assertEquals(
                    1,
                    assertIs<ShutdownReport.Clean.HandedOver>(closing.await(), "a browser never sees an acknowledgement").connections,
                )
                assertEquals(Outcome.Ok, finishing.await())
                assertEquals("finish,acknowledged,close 3", logOf(page))
            }
        }

    /** The page never answers the finish: the close comes to its limit, cuts, and says so. */
    @Test
    fun aCloseThatComesToItsLimitSaysTheSessionWasCut() =
        onEventLoop {
            coroutineScope {
                val page = finishingWhenTold()
                val session = BrowserWebTransportSession(page, "https://example.test/wt")
                val stream = session.openUni().getOrElse { fail("no stream: $it") }
                val finishing = async(start = CoroutineStart.UNDISPATCHED) { stream.closeWrite() }
                val left = assertIs<ShutdownReport.Incomplete>(session.close(WebTransportAppErrorCode(3u), within = 1.milliseconds))
                assertSame(UnfinishedWhy.LimitReached, assertIs<WebTransportSessionCut>(left.unfinished.single()).why)
                assertEquals("finish,close 3", logOf(page))
                finishing.cancel()
            }
        }

    /** An abort waits for no finish. */
    @Test
    fun anAbortClosesThePageAtOnce() =
        onEventLoop {
            coroutineScope {
                val page = finishingWhenTold()
                val session = BrowserWebTransportSession(page, "https://example.test/wt")
                val stream = session.openUni().getOrElse { fail("no stream: $it") }
                val finishing = async(start = CoroutineStart.UNDISPATCHED) { stream.closeWrite() }
                session.abort(WebTransportAppErrorCode(4u), said("given up"))
                assertEquals("finish,close 4", logOf(page))
                assertEquals(4L, (assertIs<End.WeClosed>(session.awaitEnd()).code as WireCode).wire)
                finishing.cancel()
            }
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

private fun closedRejecting(): WebTransport =
    js("({ closed: Promise.reject(new Error('connection lost')), close: function () {} })").unsafeCast<WebTransport>()

private fun closedResolving(
    code: Int,
    reason: String,
): WebTransport = js("({ closed: Promise.resolve({ closeCode: code, reason: reason }), close: function () {} })").unsafeCast<WebTransport>()

private fun closedPending(): WebTransport =
    js("({ closed: new Promise(function () {}), close: function () {} })").unsafeCast<WebTransport>()

private fun drainingWithProtocol(name: String): WebTransport =
    js(
        "({ closed: new Promise(function () {}), draining: Promise.resolve(), protocol: name, close: function () {} })",
    ).unsafeCast<WebTransport>()

/** A page whose streams' finish is answered when the test says so ([acknowledge]), and that writes down what it was asked, in order. */
private fun finishingWhenTold(): WebTransport =
    js(
        """({
            log: [],
            closed: new Promise(function () {}),
            close: function (info) { this.log.push('close ' + info.closeCode) },
            createUnidirectionalStream: function () {
                var page = this
                return Promise.resolve({ getWriter: function () { return {
                    ready: Promise.resolve(),
                    write: function () { return Promise.resolve() },
                    close: function () { page.log.push('finish'); return new Promise(function (done) { page.done = done }) },
                    abort: function () { return Promise.resolve() },
                    releaseLock: function () {}
                } } })
            }
        })""",
    ).unsafeCast<WebTransport>()

private fun acknowledge(page: WebTransport) {
    val it = page.asDynamic()
    it.log.push("acknowledged")
    it.done()
}

private fun logOf(page: WebTransport): String =
    page
        .asDynamic()
        .log
        .join(",")
        .unsafeCast<String>()
