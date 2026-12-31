@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.http.client

import com.ditchoom.http.Method
import com.ditchoom.http.NotProcessed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.EndCode
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FrameKind
import com.ditchoom.outcome.Limit
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.PeerReason
import com.ditchoom.sansio.call.ReplaySafety
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Every way a reused connection can end under a request that got no byte of an answer, against what the call says of being sent twice. A
 * replay-safe call goes again on a fresh connection whatever the link says its end was: a transport may call the server's close its own (a TLS
 * engine that answered the close_notify, a socket closed below), and the caller, who is still waiting, closed nothing. An unsafe one is never sent
 * twice.
 */
class EndOfAReusedConnectionTest {
    /** Every leaf of [End] a link can report; [listed] has a branch for each, so a leaf added to the tree does not compile until it is a row. */
    private val ends: List<End> =
        listOf(
            End.PeerFinished,
            End.PeerClosed(EndCode.None, PeerReason.None),
            End.PeerReset(EndCode.None),
            End.WeFinished,
            End.WeClosed(EndCode.None),
            End.WeReset(EndCode.None),
            End.Truncated(FrameKind.None, 1, 0),
            End.Overrun(Limit.MessageBytes, 1),
            End.Threw(IllegalStateException("a bug below")),
        ) +
            listOf(
                LossKind.Other,
                LossKind.NetworkGone,
                LossKind.PeerUnanswered,
                LossKind.DestroyedByOs,
                LossKind.EndUnconfirmed,
                LossKind.IdleTimeout,
                LossKind.KeepAliveUnanswered,
            ).map { End.Lost(it) }

    private fun listed(end: End): Boolean =
        when (end) {
            End.PeerFinished, is End.PeerClosed, is End.PeerReset,
            End.WeFinished, is End.WeClosed, is End.WeReset,
            is End.Lost, is End.Truncated, is End.Overrun, is End.Threw,
            -> ends.any { it::class == end::class }
            // The link's machines find these, never the link: one under a request is a byte the server sent.
            is End.Violated -> true
        }

    private suspend fun Origin.call(safety: ReplaySafety): Outcome<String, Failure> {
        val ex = http.begin(Route(if (safety == ReplaySafety.Safe) Method.Get else Method.Post, safety))
        ex.path("/b")
        return BuiltRequest(ex).read(Bodies.Text)
    }

    private suspend fun TestScope.forEveryEnd(test: suspend TestScope.(End, Origin) -> Unit) {
        for (end in ends) {
            assertTrue(listed(end))
            val o = Origin()
            val first = async { o.get("/a") }
            runCurrent()
            o.open().feed(Origin.ok("one"))
            assertEquals("one", first.await().value())
            test(end, o)
            o.http.endNow()
        }
    }

    private fun everyEnd(test: suspend TestScope.(End, Origin) -> Unit) = runTest { forEveryEnd(test) }

    @Test
    fun aSafeCallGoesAgainOnAFreshConnectionWhateverTheEndOfTheReusedOne() =
        everyEnd { end, o ->
            val call = async { o.call(ReplaySafety.Safe) }
            runCurrent()
            o.net.link.end(end)
            runCurrent()
            assertEquals(1, o.net.waiting, "sent again after $end")
            o.open().feed(Origin.ok("two"))
            assertEquals("two", call.await().value(), "$end")
        }

    @Test
    fun anUnsafeCallIsNeverSentTwiceAndNeverSaysTheCallerEndedIt() =
        everyEnd { end, o ->
            val call = async { o.call(ReplaySafety.Unsafe) }
            runCurrent()
            o.net.link.end(end)
            runCurrent()
            assertEquals(1, o.net.dials, "sent once with $end")
            val why: Failure = call.await().failure().raw()
            assertTrue(why !is End.ByUs && why !is NotProcessed, "$end was told as $why")
        }

    @Test
    fun anyCallAfterTheEndOfAnIdleConnectionGoesOnAFreshOne() =
        runTest {
            for (safety in listOf(ReplaySafety.Safe, ReplaySafety.Unsafe)) {
                forEveryEnd { end, o ->
                    o.net.link.end(end)
                    val call = async { o.call(safety) }
                    runCurrent()
                    assertEquals(1, o.net.waiting, "$safety after $end")
                    o.open().feed(Origin.ok("two"))
                    assertEquals("two", call.await().value(), "$safety after $end")
                }
            }
        }

    /** The client's own end is no end of a connection to get over: nothing is sent again. */
    @Test
    fun aSafeCallCutByTheClientsOwnEndIsNotSentAgain() =
        everyEnd { _, o ->
            val call = async { o.call(ReplaySafety.Safe) }
            runCurrent()
            o.http.endNow()
            runCurrent()
            assertIs<End.ByUs>(call.await().failure().raw())
            assertEquals(1, o.net.dials)
        }
}
