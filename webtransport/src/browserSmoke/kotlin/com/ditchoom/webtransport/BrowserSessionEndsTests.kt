@file:OptIn(
    com.ditchoom.io.ExperimentalIoApi::class,
    com.ditchoom.io.InternalIoApi::class,
    com.ditchoom.sansio.EngineApi::class,
    com.ditchoom.sansio.ExperimentalSansIoApi::class,
    com.ditchoom.transport.InternalSocketApi::class,
)

package com.ditchoom.webtransport

import com.ditchoom.outcome.End
import com.ditchoom.outcome.PeerReason
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.ShutdownReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.time.Duration.Companion.seconds

/** Each way a browser's session ends is told apart, once, and the same to every caller. */
class BrowserSessionEndsTests {
    private fun onEventLoop(block: suspend () -> Unit): TestResult = recordedTest { withContext(Dispatchers.Default) { block() } }

    @Test
    fun aCloseAnswersTheSideThatClosedAndIsTheOtherSidesPeerClose() =
        onEventLoop {
            val pages = PagePair()
            assertEquals(
                1,
                assertIs<ShutdownReport.Clean.HandedOver>(
                    pages.local.close(WebTransportAppErrorCode(7u), said("bye")),
                    "a browser never sees an acknowledgement",
                ).connections,
            )
            val ours = pages.local.awaitEnd()
            assertEquals(WebTransportAppErrorCode(7u).end, assertIs<End.WeClosed>(ours).code)
            val theirs = assertIs<End.PeerClosed>(pages.remote.awaitEnd())
            assertEquals(WebTransportAppErrorCode(7u).end, theirs.code)
            assertEquals(PeerReason.of("bye").toString(), theirs.reason.toString())
            // The first end stays: a later close, or abort, changes nothing.
            assertEquals(
                1,
                assertIs<ShutdownReport.Clean.HandedOver>(
                    pages.remote.close(WebTransportAppErrorCode(9u)),
                    "a browser never sees an acknowledgement",
                ).connections,
            )
            pages.local.abort(WebTransportAppErrorCode(9u))
            assertSame<End>(theirs, pages.remote.awaitEnd())
            assertSame(ours, pages.local.awaitEnd())
        }

    @Test
    fun anAbortSaysItsCodeAndReasonToTheOtherSide() =
        onEventLoop {
            val pages = PagePair()
            pages.local.abort(WebTransportAppErrorCode(8u), said("given up"))
            assertEquals(WebTransportAppErrorCode(8u).end, assertIs<End.WeClosed>(pages.local.awaitEnd()).code)
            val theirs = assertIs<End.PeerClosed>(pages.remote.awaitEnd())
            assertEquals(WebTransportAppErrorCode(8u).end, theirs.code)
            assertEquals(PeerReason.of("given up").toString(), theirs.reason.toString())
        }

    @Test
    fun aLostConnectionIsALossAlsoToTheCloseThatComesAfterIt() =
        onEventLoop {
            val pages = PagePair()
            pages.near.loses()
            val end = assertIs<End.Lost>(pages.local.awaitEnd())
            assertSame<End>(end, assertIs<UnfinishedWhy.PeerGone>(pages.local.close().cut()).end)
        }

    @Test
    fun aDrainIsAskedOnASessionThatGoesOn() =
        onEventLoop {
            val pages = PagePair()
            pages.near.drains.complete(Unit)
            assertEquals(Unit, pages.local.awaitDrain().fold({ it }, { error("ended: $it") }))
            assertEquals(
                1,
                assertIs<ShutdownReport.Clean.HandedOver>(pages.local.close(), "a browser never sees an acknowledgement").connections,
            )
        }

    @Test
    fun aSessionThatEndedUndrainedAnswersItsEnd() =
        onEventLoop {
            val pages = PagePair()
            pages.near.loses()
            assertIs<End.Lost>(pages.local.awaitDrain().fold({ error("no drain was asked") }, { it }))
        }

    private fun PagePair.held() = OwnedBrowserSession(local, LinkNames.next("webtransport"), OnThrow.Cut)

    private fun ShutdownReport.cut(): UnfinishedWhy =
        assertIs<WebTransportSessionCut>(assertIs<ShutdownReport.Incomplete>(this).unfinished.single()).why

    @Test
    fun aSessionThatWasLostIsNamedInItsOwnersReport() =
        onEventLoop {
            val pages = PagePair()
            pages.near.loses()
            val end = pages.local.awaitEnd()
            assertSame(end, assertIs<UnfinishedWhy.PeerGone>(pages.held().endGracefully(ScopeEnd.ShutdownCalled, 1.seconds).cut()).end)
            val cut = pages.held().endImmediately(ScopeEnd.ShutdownCalled, UnfinishedWhy.Immediate)
            assertSame(end, assertIs<UnfinishedWhy.PeerGone>(cut.cut()).end)
        }

    @Test
    fun aRunningSessionThatItsOwnerCutIsNamedAndOneItClosedIsClean() =
        onEventLoop {
            val cut = PagePair().held().endImmediately(ScopeEnd.ShutdownCalled, UnfinishedWhy.Immediate)
            assertSame<UnfinishedWhy>(UnfinishedWhy.Immediate, cut.cut())
            assertEquals(
                1,
                assertIs<ShutdownReport.Clean.HandedOver>(
                    PagePair().held().endGracefully(ScopeEnd.ShutdownCalled, 1.seconds),
                    "a browser never sees an acknowledgement",
                ).connections,
            )
        }

    @Test
    fun aSessionThatASideClosedIsCleanHoweverItsOwnerEnds() =
        onEventLoop {
            for (closes in listOf<suspend (PagePair) -> Unit>({ it.local.close().let { } }, { it.remote.close().let { } })) {
                val pages = PagePair()
                closes(pages)
                pages.local.awaitEnd().let { }
                assertEquals(
                    1,
                    assertIs<ShutdownReport.Clean.HandedOver>(
                        pages.held().endImmediately(ScopeEnd.ShutdownCalled, UnfinishedWhy.Immediate),
                        "a browser never sees an acknowledgement",
                    ).connections,
                )
                assertEquals(
                    1,
                    assertIs<ShutdownReport.Clean.HandedOver>(
                        pages.held().endGracefully(ScopeEnd.ShutdownCalled, 1.seconds),
                        "a browser never sees an acknowledgement",
                    ).connections,
                )
            }
        }
}
