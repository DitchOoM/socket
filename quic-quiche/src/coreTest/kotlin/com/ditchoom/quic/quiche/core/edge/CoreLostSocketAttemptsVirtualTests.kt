package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.io.datagram.PeerFamily
import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PmtuDiscovery
import com.ditchoom.quic.QuicOptions
import com.ditchoom.quic.Tracing
import com.ditchoom.quic.quiche.LinkSocketRefused
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.loop.SocketOwnership
import com.ditchoom.quic.quiche.core.testing.FakePoller
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.OnSocketLoss
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.trace.QuicTraceCapture
import com.ditchoom.quic.trace.RecordingWrites
import com.ditchoom.trace.TraceEvent
import com.ditchoom.transport.tls.ApplicationProtocol
import com.ditchoom.transport.tls.CertificateCheck
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What a client without a socket spends on getting another: each refusal of an open, an open that takes seconds, a socket that opens and
 * carries nothing, and the peer's connection ids, of which it may hold one. None of them ends the connection, and none is asked
 * for ever at a short interval.
 */
class CoreLostSocketAttemptsVirtualTests {
    private val options =
        QuicOptions.Default
            .withApplicationProtocols(listOf(ApplicationProtocol("test")))
            .withCertificateCheck(CertificateCheck.Skipped)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)
            .withPmtuDiscovery(PmtuDiscovery.Off)

    private val oneSpare = options.withActiveConnectionIdLimit(2)

    /** Every way an open is refused. */
    private val refusals: List<Beside> =
        listOf(
            DatagramRefusal.LinkRefusal.NetworkGone,
            DatagramRefusal.PeerRefusal.Unreachable.Host,
            DatagramRefusal.PeerRefusal.Unreachable.Network,
            DatagramRefusal.PeerRefusal.NotPermitted,
            DatagramRefusal.Address.Unavailable,
            DatagramRefusal.Address.FamilyUnsupported,
            DatagramRefusal.Address.NotPermitted,
            DatagramRefusal.Pin.NetworkGone,
            DatagramRefusal.Descriptors.Process,
            DatagramRefusal.LinkRefusal.Broken.Invalid,
            DatagramRefusal.LinkRefusal.Broken.OutOfMemory,
            DatagramRefusal.LinkRefusal.Broken.Aborted,
        ).map { Beside.Refused(Thrown(LinkSocketRefused(it))) } + Beside.Unpinnable

    @Test
    fun eachRefusalOfAnOpenIsOutlivedOnAnIpv4Address() = eachRefusalIsOutlived(PeerFamily.V4)

    @Test
    fun eachRefusalOfAnOpenIsOutlivedOnAnIpv6Address() = eachRefusalIsOutlived(PeerFamily.V6)

    /** Each time the carrying socket dies the next refusal answers the open, alone, and the rung after it opens. */
    private fun eachRefusalIsOutlived(family: PeerFamily) =
        VirtualPair.with(options) { pair ->
            if (family == PeerFamily.V6) onIpv6(pair)
            for ((n, refusal) in refusals.withIndex()) {
                val from = pair.now()
                val asked = pair.opensAsked
                pair.openAnswers += refusal
                pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
                pair.runUntil(within = 5.seconds) { pair.promotedAt > from }
                assertEquals(asked + 2, pair.opensAsked, "refusal $n on $family: refused once, then opened")
                assertTrue(pair.openAnswers.isEmpty(), "refusal $n was reached")
                assertEquals(family, pair.bindsAsked.last().family)
                pair.runFor(1.seconds)
                assertIs<EdgeEnd.Open>(pair.client.connection.end(), "refusal $n on $family")
            }
        }

    /** An open that takes 900 ms to be refused is followed by the next rung 250 ms after the answer, not at once. */
    @Test
    fun theNextRungIsCountedFromTheAnswerOfASlowOpen() =
        VirtualPair.with(options) { pair ->
            pair.opensTake = SLOW_OPEN
            pair.refuseOpens = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(12.seconds)
            val gaps = pair.openedAt.zipWithNext { a, b -> b - a - SLOW_OPEN.inWholeNanoseconds }
            assertTrue(gaps.size >= 4, "$gaps")
            gaps.zipWithNext { a, b -> assertTrue(b >= a * 3 / 2, "the waits after each answer do not grow: $gaps") }
            assertTrue(gaps.first() >= 249.milliseconds.inWholeNanoseconds, "$gaps")
        }

    /** An open slower than any path validation's bound is waited for: giving it up only asks for one as slow again. */
    @Test
    fun anOpenThatTakesSevenSecondsIsWaitedForAndCarries() =
        VirtualPair.with(options) { pair ->
            pair.opensTake = 7.seconds
            val from = pair.now()
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 8.seconds) { pair.promotedAt > from }
            assertEquals(1, pair.opensAsked)
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /**
     * The peer gives one spare id. The Wi-Fi that died still takes a socket: it is not given that id, so the mobile network named half a
     * second later is.
     */
    @Test
    fun theLastSpareIdIsKeptForTheNetworkTheNewsNames() =
        lostWithNews(oneSpare) { run ->
            val pair = run.pair
            assertEquals(1L, pair.clientSpareIds(), "precondition")
            pair.defaultDark = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(500.milliseconds)
            assertEquals(1L, pair.clientSpareIds(), "the last id was spent before any news")
            onCellular(run)
        }

    /** The same with an id to spare: the first attempt takes one at once, and the last one waits for the news. */
    @Test
    fun withTwoSpareIdsTheFirstAttemptTakesOneAndTheNewsTheOther() =
        lostWithNews(options.withActiveConnectionIdLimit(3)) { run ->
            val pair = run.pair
            assertEquals(2L, pair.clientSpareIds(), "precondition")
            pair.defaultDark = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(15.seconds)
            assertEquals(1, pair.opensAsked, "the attempt that did not answer stands, probed with the id it has")
            assertEquals(1L, pair.clientSpareIds(), "the last id was spent before any news")
            onCellular(run)
        }

    /** The peer gives one spare id and no news ever comes: the network is as it was, so the id is spent on it after a short wait. */
    @Test
    fun theLastSpareIdIsSpentOnTheSameNetworkWhenNoNewsComes() =
        VirtualPair.with(oneSpare) { pair ->
            val from = pair.now()
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 4.seconds) { pair.promotedAt > from }
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /** The ids are used up and the news names a network no id can reach: the connection waits for its idle timeout, and polls nothing. */
    @Test
    fun withNoIdLeftNewsDoesNotEndTheConnectionAndNothingPolls() =
        lostWithNews(oneSpare) { run ->
            val pair = run.pair
            pair.defaultDark = true
            pair.unpinnedHost = peerKeyOf(OTHER_ADDRESS, 0)
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(4.seconds)
            assertEquals(0L, pair.clientSpareIds(), "precondition: the id is spent")
            run.route = RouteSource.Resolved(THIRD_ADDRESS)
            run.monitor.names(STANDBY_CELLULAR)
            pair.runFor(5.seconds)
            assertIs<EdgeEnd.Open>(pair.client.connection.end(), "the news ended it: ${pair.client.connection.end()}")
            run.stopEcho()
            val before = pair.passes
            pair.runFor(10.seconds)
            assertTrue(pair.passes - before < QUIET_PASSES * 10, "${pair.passes - before} passes in 10 s with nothing to do")
            // The attempt that stands answers after all: its network came back.
            pair.defaultDark = false
            val from = pair.now()
            pair.runUntil(within = 20.seconds) { pair.promotedAt > from }
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /** The dead socket is never given to the poller again, not when another one takes its place either: it may be closed. */
    @Test
    fun aSocketThatFailedIsNotPolledAgainWhenItIsReplaced() =
        VirtualPair.with(options) { pair ->
            val poller = pair.client.loop.poller as FakePoller
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            val before = poller.adds
            pair.runUntil(within = 5.seconds) { pair.promotedAt > 0 }
            pair.runFor(100.milliseconds)
            assertEquals(2, poller.adds - before, "the second socket as it opens, and as it carries")
        }

    /** A socket whose reads throw is read no more, whatever it said it held back: the loop sleeps until the next rung. */
    @Test
    fun aSocketWhoseReadsThrowIsNotReadAgainWhileNoOtherOpens() =
        VirtualPair.with(options) { pair ->
            pair.refuseOpens = true
            pair.carryingReadsThrow()
            pair.client.loop.port
                .poke()
            pair.runFor(1.seconds)
            val before = pair.passes
            pair.runFor(5.seconds)
            assertTrue(pair.passes - before < QUIET_PASSES * 5, "${pair.passes - before} passes in 5 s")
            pair.refuseOpens = false
            pair.runUntil(within = 20.seconds) { pair.promotedAt > 0 }
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /** A socket that opens and carries nothing is given up, and the next one is asked, which carries. */
    @Test
    fun aReplacementThatOpensButCarriesNothingIsGivenUpForAnother() =
        VirtualPair.with(options) { pair ->
            // The next two ports are dead: the network took the address and routes none of it.
            pair.deadClientPorts += pair.clientPort() + 1
            pair.deadClientPorts += pair.clientPort() + 2
            val from = pair.now()
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 12.seconds) { pair.promotedAt > from }
            assertEquals(3, pair.opensAsked)
            assertEquals(1, pair.clientSockets, "the dead ones were closed")
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /** News of another network while a replacement on the old one is being validated is not made to wait for its end. */
    @Test
    fun newsReplacesAnAttemptThatHasNotAnswered() =
        lostWithNews(options) { run ->
            val pair = run.pair
            pair.defaultDark = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(200.milliseconds)
            assertEquals(2, pair.clientSockets, "precondition: a replacement is being validated")
            onCellular(run)
        }

    /** The second socket was being probed already when the carrying one died: it carries at once. */
    @Test
    fun aSocketBeingProbedCarriesAtOnceWhenTheCarryingOneDies() =
        VirtualPair.with(options) { pair ->
            pair.client.parts.migrate(ANY_V4, RttPrior.CONFIGURED, pair.freshNetwork())
            pair.runUntil(within = 1.seconds) { pair.clientSockets == 2 }
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runFor(1.milliseconds)
            assertTrue("Migrated" in pair.marks(this), "${pair.marks(this)}")
            pair.runUntil(within = 1.seconds) { pair.promotedAt > 0 }
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    /**
     * The second socket's path did not answer and is to be tried again only later; its network works now, and the carrying socket dies. What
     * failed says nothing of a connection without a socket: another one is asked at once.
     */
    @Test
    fun aMoveThatWaitsForItsNextTryIsReplacedAtOnceWhenTheCarryingSocketDies() =
        diesWhileStranded(options) { pair, asked -> assertEquals(asked + 1, pair.opensAsked) }

    /** The same with no other id to ask one with: the second socket itself is tried at once. */
    @Test
    fun aMoveThatWaitsForItsNextTryOnTheLastIdIsTriedAtOnceWhenTheCarryingSocketDies() =
        diesWhileStranded(oneSpare) { pair, asked -> assertEquals(asked, pair.opensAsked) }

    private fun diesWhileStranded(
        options: QuicOptions,
        opened: (VirtualPair, Int) -> Unit,
    ) = VirtualPair.with(options) { pair ->
        pair.strandAMove(this)
        val asked = pair.opensAsked
        val from = pair.now()
        pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
        pair.runUntil(within = 20.seconds) { pair.promotedAt > from }
        val took = pair.promotedAt - from
        assertTrue(took <= SOON, "a path ${took / 1_000_000} ms after the socket died")
        opened(pair, asked)
        assertIs<EdgeEnd.Open>(pair.client.connection.end())
    }

    /**
     * Neither end has an idle timeout: a client without a network lives until it is closed, and asks for a socket ever less often, a few
     * times an hour once the ladder is at its top; a network that comes back is taken at once.
     */
    @Test
    fun withNoIdleTimeoutItLivesOnAndAsksOnlyAFewTimesAnHour() = neverPolls(asks = 1..HOURLY) { it.refuseOpens = true }

    /** The same where each socket opens and none carries: the last one stands, on its id, and is probed as rarely. */
    @Test
    fun withNoIdleTimeoutSocketsThatCarryNothingAreAskedOnlyAFewTimesAnHour() = neverPolls(asks = 0..0) { it.defaultDark = true }

    private fun neverPolls(
        asks: IntRange,
        offline: (VirtualPair) -> Unit,
    ) = lostWithNews(options.withIdleTimeout(IdleTimeout.Never)) { run ->
        val pair = run.pair
        run.stopEcho()
        run.monitor.state.value = NetworkState.Offline
        offline(pair)
        pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
        pair.runFor(20.minutes)
        val asked = pair.opensAsked
        val passes = pair.passes
        pair.runFor(1.hours)
        assertIs<EdgeEnd.Open>(pair.client.connection.end(), "ended with no idle timeout: ${pair.client.connection.end()}")
        assertTrue(pair.opensAsked - asked in asks, "${pair.opensAsked - asked} opens in an hour")
        assertTrue(pair.passes - passes <= HOURLY * QUIET_PASSES, "${pair.passes - passes} passes in an hour")
        pair.refuseOpens = false
        onCellular(run)
    }

    /** The handshake is not confirmed: no other socket may carry it (RFC 9000 §9), so it ends with its socket. */
    @Test
    fun beforeTheHandshakeIsConfirmedTheConnectionEndsWithItsSocket() {
        val told = ArrayList<TraceEvent>()
        VirtualPair.with(options.recordedIn(told), start = PairStart.Started) { pair ->
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 1.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.SocketFailed>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            assertEquals(0, pair.opensAsked)
            assertNotToldItLivesOn(told)
        }
    }

    /** The peer forbids migration: the same. */
    @Test
    fun aConnectionWhosePeerForbidsMigrationEndsWithItsSocket() {
        val told = ArrayList<TraceEvent>()
        VirtualPair.with(options.recordedIn(told), serverOptions = { it.withMigration(MigrationPolicy.Forbidden) }) { pair ->
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 1.seconds) { pair.client.connection.end() is EdgeEnd.Ended }
            assertIs<ConnEnd.SocketFailed>(assertIs<EdgeEnd.Ended>(pair.client.connection.end()).end)
            assertEquals(0, pair.opensAsked)
            assertNotToldItLivesOn(told)
        }
    }

    private fun QuicOptions.recordedIn(told: MutableList<TraceEvent>): QuicOptions =
        withTrace(Tracing.Captured(QuicTraceCapture.sharing { told += it }.withWrites(RecordingWrites.Through)))

    private fun assertNotToldItLivesOn(told: List<TraceEvent>) {
        assertTrue(told.any { it is TraceEvent.DgramOut }, "the recording holds nothing")
        assertEquals(emptyList(), told.filterIsInstance<TraceEvent.PathState>().map { it.phase }.filter { it == "SocketLost" })
    }

    @Test
    fun onlyAnOwnedSocketOfAConnectionThatMovesOnItsOwnIsReplaced() {
        for (policy in listOf(
            MigrationPolicy.Automatic,
            MigrationPolicy.Manual,
            MigrationPolicy.Forbidden,
            MigrationPolicy.Pinned(NetworkKind.Wifi),
        )) {
            assertEquals(OnSocketLoss.Ends, onSocketLossOf(SocketOwnership.Lent, policy), "lent, $policy")
            val owned = if (policy == MigrationPolicy.Automatic) OnSocketLoss.Replaced else OnSocketLoss.Ends
            assertEquals(owned, onSocketLossOf(SocketOwnership.Owned, policy), "owned, $policy")
        }
    }

    /** The standby link a rung was owed toward is let go while no socket carries: the default route is asked instead. */
    @Test
    fun aRungOwedTowardAStandbyThatIsLetGoIsAskedOfTheDefaultRoute() =
        standbyRun(options.withStandbyLink(com.ditchoom.network.StandbyLink.KeepCellularReady)) { run ->
            val pair = run.pair
            pair.refuseOpens = true
            pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
            pair.runUntil(within = 5.seconds) { run.pinned > 0 }
            run.standby.detach()
            pair.client.parts.unpinned()
            pair.runFor(10.milliseconds)
            pair.refuseOpens = false
            val from = pair.now()
            pair.runUntil(within = 5.seconds) { pair.promotedAt > from }
            assertIs<EdgeEnd.Open>(pair.client.connection.end())
        }

    private suspend fun CoroutineScope.onCellular(run: StandbyRun) {
        val pair = run.pair
        pair.defaultDark = false
        pair.unpinnedHost = peerKeyOf(THIRD_ADDRESS, 0)
        run.route = RouteSource.Resolved(THIRD_ADDRESS)
        val from = pair.now()
        run.monitor.names(STANDBY_CELLULAR)
        pair.runUntil(within = 5.seconds) { pair.promotedAt >= from && pair.clientAddress().sameHostAs(peerKeyOf(THIRD_ADDRESS, 0)) }
        val took = pair.promotedAt - from
        assertTrue(took <= SOON, "a path ${took / 1_000_000} ms after the news")
        pair.runFor(500.milliseconds)
        assertIs<EdgeEnd.Open>(pair.client.connection.end())
    }

    private suspend fun onIpv6(pair: VirtualPair) {
        pair.unpinnedHost = peerKeyOf(IPV6_ADDRESS, 0)
        val from = pair.now()
        pair.carryingDies(DatagramRefusal.LinkRefusal.Closed)
        pair.runUntil(within = 2.seconds) { pair.promotedAt > from }
        pair.runFor(1.seconds)
        assertEquals(PeerFamily.V6, pair.clientAddress().family, "precondition: an IPv6 address carries")
    }

    private fun lostWithNews(
        options: QuicOptions,
        body: suspend CoroutineScope.(StandbyRun) -> Unit,
    ) = standbyRun(options, attached = false, body = body)

    private fun PeerKey.sameHostAs(other: PeerKey): Boolean = family == other.family && hi == other.hi && lo == other.lo

    private companion object {
        const val OTHER_ADDRESS = "127.0.0.9"
        const val THIRD_ADDRESS = "127.0.0.10"
        const val IPV6_ADDRESS = "2001:db8::9"
        val SLOW_OPEN: Duration = 900.milliseconds

        /** A few round trips of the pair's 60 ms, and no rung of the ladder's waits. */
        const val SOON = 240_000_000L

        /** The most sockets asked in an hour with no news. */
        const val HOURLY = 20

        /** The most passes of the pair's loops one attempt, or one second of silence, may cost. */
        const val QUIET_PASSES = 80
    }
}
