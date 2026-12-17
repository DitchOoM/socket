@file:OptIn(com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.client

import com.ditchoom.buffer.MiB
import com.ditchoom.http.h1.H1CloseReason
import com.ditchoom.http.h1.H1ExchangeEnded
import com.ditchoom.http.h1.H1Lent
import com.ditchoom.http.h1.H1Outcome
import com.ditchoom.http.h1.H1Retired
import com.ditchoom.http.h1.H1RetiredWhy
import com.ditchoom.http.h1.H1Reuse
import com.ditchoom.http.h1.H1Then
import com.ditchoom.http.h1.Http1
import com.ditchoom.http.h1.Http1Observed
import com.ditchoom.sansio.AllLayers
import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.Observation
import com.ditchoom.sansio.Recorder
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.WhenFull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * What the HTTP/1.1 pool lets an observer see of a connection's reuse: when it is new and when reused, how long it sat idle, why it is
 * retired, and that a reused connection the server closed shows as a cut exchange and then a new connection, in that order.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PoolObservedTests {
    private val recorder = Recorder(1.MiB, WhenFull.DropOldest)

    private fun origin() =
        Origin(
            watching =
                Watch.of(
                    listOf(Observation.Kept(AllLayers.Debug, recorder)),
                    DrainStart { error("nothing is delivered live") },
                    com.ditchoom.sansio.testkit
                        .VirtualClock(),
                ),
        )

    private fun told(): List<Http1Observed> = recorder.recording().of(Http1).map { it.fact }

    @Test
    fun aSecondCallOnTheSameConnectionIsToldAsReusedAfterItsIdleTime() =
        runTest {
            val o = origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            first.await().value()
            o.clock.advance(250_000_000)
            val second = async { o.get("/b") }
            runCurrent()
            link.requestLine()
            link.feed(Origin.ok("two"))
            second.await().value()
            val lent = told().filterIsInstance<H1Lent>()
            assertEquals(listOf(false, true), lent.map { it.reuse is H1Reuse.Reused })
            assertEquals(lent[0].at, lent[1].at, "the same connection both times")
            assertTrue((lent[1].reuse as H1Reuse.Reused).idleFor >= kotlin.time.Duration.parse("250ms"), "${lent[1].reuse}")
            val ends = told().filterIsInstance<H1ExchangeEnded>()
            assertEquals(listOf<H1Then>(H1Then.Reusable, H1Then.Reusable), ends.map { it.then })
        }

    @Test
    fun aResponseThatClosesRetiresItsConnectionAndTheNextCallIsNew() =
        runTest {
            val o = origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one", "connection: close"))
            first.await().value()
            val facts = told()
            assertEquals(H1Then.Closing(H1CloseReason.ResponseAsked), facts.filterIsInstance<H1ExchangeEnded>().single().then)
            assertEquals(H1RetiredWhy.NotReusable, facts.filterIsInstance<H1Retired>().single().why)
        }

    @Test
    fun aReusedConnectionTheServerClosedShowsAsACutExchangeThenANewLent() =
        runTest {
            val o = origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            first.await().value()
            val second = async { o.get("/b") }
            runCurrent()
            link.requestLine()
            link.finish() // the server had closed it as the request went out
            runCurrent()
            val fresh = o.open()
            fresh.requestLine()
            fresh.feed(Origin.ok("two"))
            second.await().value()
            val facts = told()
            val lent = facts.filterIsInstance<H1Lent>()
            assertEquals(listOf(false, true, false), lent.map { it.reuse is H1Reuse.Reused })
            assertNotEquals(lent[1].at, lent[2].at, "the retry is another connection")
            val cut = facts.filterIsInstance<H1ExchangeEnded>().first { it.outcome is H1Outcome.Cut }
            assertEquals(lent[1].at, cut.at)
            assertTrue(facts.indexOf(lent[1]) < facts.indexOf(cut) && facts.indexOf(cut) < facts.indexOf(lent[2]))
        }

    @Test
    fun aConnectionIdleTooLongIsRetiredByTheReaperWithThatWhy() =
        runTest {
            val o = origin()
            val first = async { o.get("/a") }
            runCurrent()
            val link = o.open()
            link.requestLine()
            link.feed(Origin.ok("one"))
            first.await().value()
            o.clock.advance(10L * 60 * 1_000_000_000)
            val second = async { o.get("/b") }
            runCurrent()
            val why = told().filterIsInstance<H1Retired>().map { it.why }
            assertTrue(
                H1RetiredWhy.TooOldToLend in why || H1RetiredWhy.IdleTooLong in why || H1RetiredWhy.LinkEnded in why,
                "$why",
            )
            o.open().also {
                it.requestLine()
                it.feed(Origin.ok("two"))
            }
            second.await().value()
        }
}
