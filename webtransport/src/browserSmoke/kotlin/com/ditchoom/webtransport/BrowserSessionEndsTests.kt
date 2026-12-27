@file:OptIn(com.ditchoom.io.ExperimentalIoApi::class, com.ditchoom.io.InternalIoApi::class)

package com.ditchoom.webtransport

import com.ditchoom.outcome.End
import com.ditchoom.outcome.PeerReason
import com.ditchoom.testkit.flight.recordedTest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Each way a browser's session ends is told apart, once, and the same to every caller. */
class BrowserSessionEndsTests {
    private fun onEventLoop(block: suspend () -> Unit): TestResult = recordedTest { withContext(Dispatchers.Default) { block() } }

    @Test
    fun aCloseAnswersTheSideThatClosedAndIsTheOtherSidesPeerClose() =
        onEventLoop {
            val pages = PagePair()
            val ours = pages.local.close(WebTransportAppErrorCode(7u), "bye")
            assertEquals(WebTransportAppErrorCode(7u).end, assertIs<End.WeClosed>(ours).code)
            val theirs = assertIs<End.PeerClosed>(pages.remote.awaitEnd())
            assertEquals(WebTransportAppErrorCode(7u).end, theirs.code)
            assertEquals(PeerReason.of("bye").toString(), theirs.reason.toString())
            // The first end stays: a later close changes nothing and is told it.
            assertSame<End>(theirs, pages.remote.close(WebTransportAppErrorCode(9u)))
            assertSame(ours, pages.local.close(WebTransportAppErrorCode(9u)))
        }

    @Test
    fun aLostConnectionIsALossAlsoToTheCloseThatComesAfterIt() =
        onEventLoop {
            val pages = PagePair()
            pages.near.loses()
            assertIs<End.Lost>(pages.local.awaitEnd())
            assertIs<End.Lost>(pages.local.close())
        }

    @Test
    fun aDrainIsAskedOnASessionThatGoesOn() =
        onEventLoop {
            val pages = PagePair()
            pages.near.drains.complete(Unit)
            assertEquals(Unit, pages.local.awaitDrain().fold({ it }, { error("ended: $it") }))
            assertIs<End.WeClosed>(pages.local.close())
        }

    @Test
    fun aSessionThatEndedUndrainedAnswersItsEnd() =
        onEventLoop {
            val pages = PagePair()
            pages.near.loses()
            assertIs<End.Lost>(pages.local.awaitDrain().fold({ error("no drain was asked") }, { it }))
        }
}
