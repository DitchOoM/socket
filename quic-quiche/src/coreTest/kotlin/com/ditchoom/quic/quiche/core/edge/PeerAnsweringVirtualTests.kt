@file:OptIn(ExperimentalMultipathApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.quic.ExperimentalMultipathApi
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.PeerAnswering
import com.ditchoom.quic.QuicMultipath
import com.ditchoom.quic.QuicPath
import com.ditchoom.quic.QuicPathUse
import com.ditchoom.quic.QuicRoundTrip
import com.ditchoom.quic.QuicStatsRead
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.quic.quiche.toSocketAddress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** When an application hears that its peer does not answer, and which paths its connection has meanwhile. Real quiche, core and feed on virtual time. */
class PeerAnsweringVirtualTests {
    private class Heard(
        val at: Long,
        val now: PeerAnswering,
    ) {
        override fun toString() = "${at / 1_000_000} ms: $now"
    }

    private fun CoroutineScope.watch(run: StandbyRun): List<Heard> {
        val heard = ArrayList<Heard>()
        launch {
            run.pair.client.connection.edge.answers
                .asRead()
                .collect { heard += Heard(run.pair.now(), it) }
        }.also { job ->
            run.pair.client.connection.edge.closed
                .invokeOnCompletion { job.cancel() }
        }
        return heard
    }

    /** Told within seconds, since the first question without an answer, once however many ports and networks are tried, and over with the first answer. */
    @Test
    fun aSilenceIsToldOnceWithinSecondsAndTakenBackByTheFirstAnswer() =
        standbyRun(LONG_IDLE) { run ->
            run.pair.runFor(3.seconds)
            val heard = watch(run)
            val local = run.carried.local.toSocketAddress()
            run.pair.defaultDark = true
            run.pair.pinnedDark = true
            val dark = run.pair.now()
            run.pair.runFor(40.seconds)
            assertEquals(listOf(PeerAnswering.Yes::class, PeerAnswering.NotSince::class), heard.map { it.now::class }, "$heard")
            val told = assertIs<PeerAnswering.NotSince>(heard.last().now)
            assertTrue(
                (heard.last().at - dark).nanoseconds in 2.seconds..5.seconds,
                "told ${(heard.last().at - dark).nanoseconds} after the network went",
            )
            assertEquals(local, told.path.local)
            assertEquals(STANDBY_WIFI, told.path.network)
            // On the pair's clock. What was under way as the network went is without an answer too.
            val firstAsk = began(run, told)
            assertTrue(firstAsk in (dark - ROUND_TRIP)..(dark + StandbyRun.ECHO_EVERY_NANOS), "asked first at $firstAsk, dark at $dark")
            run.pair.defaultDark = false
            run.pair.pinnedDark = false
            run.pair.runFor(30.seconds)
            assertEquals(PeerAnswering.Yes, heard.last().now)
            assertEquals(3, heard.size, "$heard")
            run.pair.client.connection
                .closeNow(com.ditchoom.quic.QuicError.NoError)
            run.pair.runFor(1.seconds)
        }

    /**
     * Both networks are dark, and mobile comes back for one question, so the connection moves there and is not answered again. That is one silence, since the first
     * question on Wi-Fi, and what the application holds names the path the connection is on.
     */
    @Test
    fun aMoveInSilenceIsToldWithThePathItWentTo() =
        standbyRun(LONG_IDLE) { run ->
            run.pair.runFor(3.seconds)
            val heard = watch(run)
            run.pair.defaultDark = true
            run.pair.pinnedDark = true
            run.pair.runUntil(within = 10.seconds) { heard.size == 2 }
            run.pair.pinnedDark = false
            run.pair.runUntil(within = 30.seconds) { run.carried.pin is SocketPin.Network }
            run.pair.pinnedDark = true
            val first = assertIs<PeerAnswering.NotSince>(heard.last().now, "$heard")
            assertEquals(STANDBY_WIFI, first.path.network)
            val since = began(run, first)
            run.pair.runFor(20.seconds)
            val told = assertIs<PeerAnswering.NotSince>(heard.last().now, "$heard")
            assertEquals(3, heard.size, "$heard")
            assertEquals(STANDBY_CELLULAR, told.path.network, "$heard")
            assertEquals(run.carried.local.toSocketAddress(), told.path.local, "$heard")
            assertEquals(since, began(run, told), "one silence, since the first question")
            run.pair.pinnedDark = false
            run.pair.runFor(60.seconds)
            assertEquals(PeerAnswering.Yes, heard.last().now)
            assertEquals(4, heard.size, "$heard")
            run.pair.client.connection
                .closeNow(com.ditchoom.quic.QuicError.NoError)
            run.pair.runFor(1.seconds)
        }

    /** Nobody sends for ten minutes, and that is no silence: nothing is asked for it, and nothing told. */
    @Test
    fun aConnectionThatOwesNoAnswerIsNeverSilent() =
        standbyRun(LONG_IDLE) { run ->
            run.pair.runFor(3.seconds)
            run.stopEcho()
            run.pair.runFor(10.seconds)
            val heard = watch(run)
            val sent = run.pair.receivedAtServer.size
            run.pair.runFor(10.minutes)
            assertEquals(listOf(PeerAnswering.Yes), heard.map { it.now })
            assertEquals(sent, run.pair.receivedAtServer.size, "an idle connection asked")
            run.pair.client.connection
                .closeNow(com.ditchoom.quic.QuicError.NoError)
            run.pair.runFor(1.seconds)
        }

    /** A socket that dies and is there again at once is the client's own affair; one that stays away for as long as a peer is given to answer is told. */
    @Test
    fun aLostSocketIsToldOnceItStaysAway() =
        standbyRun(LONG_IDLE, attached = false) { run ->
            run.pair.runFor(3.seconds)
            val heard = watch(run)
            run.pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            run.pair.runFor(3.seconds)
            assertEquals(listOf(PeerAnswering.Yes), heard.map { it.now })
            run.pair.refuseOpens = true
            val died = run.pair.now()
            run.pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            run.pair.runFor(3.seconds)
            assertEquals(listOf(PeerAnswering.Yes), heard.map { it.now })
            run.pair.runFor(10.seconds)
            assertEquals(2, heard.size, "$heard")
            val told = assertIs<PeerAnswering.NotSince>(heard.last().now)
            val since = began(run, told)
            assertEquals(died / 1_000_000_000, since / 1_000_000_000, "since $since, the socket gone at $died")
            run.pair.refuseOpens = false
            run.pair.runFor(60.seconds)
            assertEquals(PeerAnswering.Yes, heard.last().now)
            assertEquals(3, heard.size, "$heard")
            run.pair.client.connection
                .closeNow(com.ditchoom.quic.QuicError.NoError)
            run.pair.runFor(1.seconds)
        }

    /** The path on mobile takes over in the moment Wi-Fi counts as silent: there is nothing to tell. */
    @Test
    fun whereASecondPathIsReadyNothingIsTold() =
        standbyRun(BOTH, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            val heard = watch(run)
            run.onStandby()
            run.pair.runFor(3.seconds)
            assertEquals(listOf(PeerAnswering.Yes), heard.map { it.now })
            run.pair.client.connection
                .closeNow(com.ditchoom.quic.QuicError.NoError)
            run.pair.runFor(1.seconds)
        }

    /** With two paths each stands in the list with its own network: the one that carries, and the one that is ready. */
    @Test
    fun twoPathsAreTwoInTheList() =
        standbyRun(BOTH, delivery = Delivery.ToAddress) { run ->
            run.pair.runFor(3.seconds)
            val (carries, ready) = paths(run).also { assertEquals(2, it.size, "$it") }
            assertEquals(QuicPathUse.Carries, carries.use)
            assertEquals(run.carried.local.toSocketAddress(), carries.ends.local)
            assertEquals(STANDBY_WIFI, carries.ends.network)
            assertIs<QuicRoundTrip.Measured>(carries.roundTrip)
            assertEquals(QuicPathUse.Ready, ready.use)
            assertEquals(STANDBY_CELLULAR, ready.ends.network)
            run.onStandby()
            run.pair.runFor(100.milliseconds)
            assertEquals(STANDBY_CELLULAR, paths(run).first().ends.network)
        }

    /** While mobile is asked and has not answered its path waits; the one that was left says so. */
    @Test
    fun aPathThatWasAskedWaitsAndOneThatWasLeftIsNotReady() =
        standbyRun(LONG_IDLE) { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.pinnedDark = true
            run.pair.runUntil(within = 10.seconds) { run.pinned == 1 && run.pair.clientSockets == 2 }
            run.pair.runFor(100.milliseconds)
            val asked = paths(run)
            assertEquals(listOf(QuicPathUse.Carries, QuicPathUse.Waits), asked.map { it.use }, "$asked")
            assertEquals(STANDBY_CELLULAR, asked.last().ends.network)
            assertIs<QuicRoundTrip.Assumed>(asked.last().roundTrip)
            run.pair.pinnedDark = false
            run.onStandby()
            run.pair.runFor(100.milliseconds)
            val moved = paths(run)
            assertEquals(QuicPathUse.Carries, moved.first().use)
            assertEquals(STANDBY_CELLULAR, moved.first().ends.network)
            assertTrue(moved.drop(1).all { it.use == QuicPathUse.Left }, "$moved")
        }

    /** When [told]'s silence began, on the pair's virtual clock, which its mark is of. */
    private fun began(
        run: StandbyRun,
        told: PeerAnswering.NotSince,
    ): Long = run.pair.now() - told.since.elapsedNow().inWholeNanoseconds

    private suspend fun CoroutineScope.paths(run: StandbyRun): List<QuicPath> {
        var read: QuicStatsRead = QuicStatsRead.Ended
        launch {
            read =
                run.pair.client.connection
                    .stats()
        }
        run.pair.runUntil { read is QuicStatsRead.Read }
        return assertIs<QuicStatsRead.Read>(read).stats.paths
    }

    private companion object {
        /** Of the pair's link, in nanoseconds. */
        const val ROUND_TRIP = 60_000_000L
        val BOTH = STANDBY_OPTIONS.withMultipath(QuicMultipath.OneSpare)
        val LONG_IDLE = STANDBY_OPTIONS.withIdleTimeout((IdleTimeout.After.of(20.minutes) as IdleTimeout.After.Made.Ok).timeout)
    }
}
