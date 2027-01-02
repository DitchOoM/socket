@file:OptIn(InternalSocketApi::class, InternalIoApi::class, ExperimentalSansIoApi::class, EngineApi::class)

package com.ditchoom.udp

import com.ditchoom.io.InternalIoApi
import com.ditchoom.outcome.Failure
import com.ditchoom.sansio.EngineApi
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ScopeEnd
import com.ditchoom.sansio.UnfinishedWhy
import com.ditchoom.sansio.Where
import com.ditchoom.transport.ConnectionScope
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.LinkNames
import com.ditchoom.transport.OnThrow
import com.ditchoom.transport.Owned
import com.ditchoom.transport.Shutdown
import com.ditchoom.transport.ShutdownReport
import com.ditchoom.transport.datagram.Flush
import com.ditchoom.transport.datagram.OwnedUdp
import com.ditchoom.transport.datagram.PeerNotSent
import com.ditchoom.transport.datagram.UdpBody
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.time.Duration

/**
 * A later end of a socket tells the first end's report again, and never a claim of its own: the first end may have said HandedOver or
 * Incomplete, and a second one that said Confirmed would be a fact nobody checked. Each order is forced.
 */
class LaterEndTests {
    private class Quiet : UdpBody {
        override fun flushQueued(): Flush = Flush.Drained

        override fun queuedNow(): List<PeerNotSent> = emptyList()

        override fun discardQueued() = Unit

        override fun closeSockets(): Failure? = null
    }

    /** An owned whose ends wait for the test, then are the real socket's. */
    private class Gated(
        private val real: OwnedUdp,
        val open: CompletableDeferred<Unit> = CompletableDeferred(),
        val entered: CompletableDeferred<Unit> = CompletableDeferred(),
    ) : Owned {
        override val at: Where.Link get() = real.at
        override val onThrow: OnThrow get() = real.onThrow

        override suspend fun endGracefully(
            by: ScopeEnd,
            within: Duration,
        ): ShutdownReport {
            entered.complete(Unit)
            open.await()
            return real.endGracefully(by, within)
        }

        override suspend fun endImmediately(
            by: ScopeEnd,
            why: UnfinishedWhy,
        ): ShutdownReport {
            entered.complete(Unit)
            open.await()
            return real.endImmediately(by, why)
        }
    }

    private val clock = LinkTestClock()

    private fun socket(sent: Boolean): OwnedUdp = OwnedUdp(Quiet(), LinkNames.next("udp"), OnThrow.Cut, clock).also { if (sent) it.sent() }

    @Test
    fun aLaterEndOfASocketThatSentTellsTheFirstOnesHandedOverNotConfirmed() =
        runTest {
            val owned = socket(sent = true)
            val first = owned.closeAlone(Shutdown.Immediate)
            assertEquals(1, assertIs<ShutdownReport.Clean.HandedOver>(first).connections)
            assertSame(
                first,
                owned.endImmediately(ScopeEnd.ShutdownCalled, UnfinishedWhy.Immediate),
                "the owner's end after the app's close",
            )
            assertSame(first, owned.endGracefully(ScopeEnd.ShutdownCalled, Duration.ZERO), "a graceful one too")
            assertSame(first, owned.closeAlone(Shutdown.Graceful()), "and the app's second close")
        }

    @Test
    fun anOwnersEndThatLosesTheRaceToTheAppsCloseStillCountsTheConnectionOnce() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job() + StandardTestDispatcher(testScheduler)), LinkTestClock().config())
            val real = socket(sent = true)
            val gated = Gated(real)
            val place = assertNotNull(owner.admit(gated))
            real.placedOn(owner, place)
            // The owner took the socket and is on its way to end it; the app's close gets in first and finishes.
            val shutdown = async(start = CoroutineStart.UNDISPATCHED) { owner.shutdown(Shutdown.Immediate) }
            runCurrent()
            gated.entered.await()
            assertFalse(shutdown.isCompleted, "the owner took the socket, is ending it, and waits for the test")
            val app = real.closeAlone(Shutdown.Immediate)
            assertEquals(1, assertIs<ShutdownReport.Clean.HandedOver>(app).connections)
            gated.open.complete(Unit)
            assertEquals(
                1,
                assertIs<ShutdownReport.Clean.HandedOver>(shutdown.await(), "the owner hears the end that was the first, once").connections,
            )
        }

    @Test
    fun aPlaceThatComesAfterTheSocketEndedIsLeftWithItsReport() =
        runTest {
            val owner = ConnectionScope(CoroutineScope(Job() + StandardTestDispatcher(testScheduler)), LinkTestClock().config())
            val real = socket(sent = true)
            val first = real.closeAlone(Shutdown.Immediate)
            val place = assertNotNull(owner.admit(real))
            real.placedOn(owner, place)
            assertFalse(owner.leave(place, first), "the socket was over before its place came: the place is already given back")
        }
}
