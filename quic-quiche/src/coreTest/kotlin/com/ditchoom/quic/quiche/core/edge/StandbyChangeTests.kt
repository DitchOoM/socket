package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicStaysBecause
import com.ditchoom.quic.StandbyLinkChange
import com.ditchoom.quic.quiche.core.path.FeedWake
import com.ditchoom.quic.quiche.core.udp.SocketPin
import com.ditchoom.transport.network.DefaultRoute
import com.ditchoom.transport.network.StandbyGrant
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * The standby link a live connection is asked to keep, changed at run time: the hold is taken and released by the
 * network feed alone, once each, on every end; a change after the end changes nothing; and an ask never replaces a
 * later one.
 */
class StandbyChangeTests {
    /** A connection under OnDemand holds nothing until asked; KeepReady then takes the hold, once. */
    @Test
    fun onDemandToKeepMidConnectionTakesTheHold() =
        standbyRun(options = STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand)) { run ->
            run.pair.runFor(1.seconds)
            assertEquals(0, run.standby.holds, "an OnDemand connection took a hold")
            assertIs<StandbyLinkChange.Asked>(
                run.pair.client.connection
                    .changeStandbyLink(StandbyLink.KeepReady),
            )
            run.pair.runFor(1.seconds)
            assertEquals(1, run.standby.holds, "the change did not take the hold")
            run.onStandby()
            assertIs<SocketPin.Network>(run.carried.pin)
            assertEquals(1, run.standby.holds, "the hold was taken again for the same ask")
        }

    /**
     * OnDemand while the standby link carries keeps the hold until the way back to the default route validates: the
     * platform tears the standby link down at the release, and released at once the path that carries would die. The
     * hold is released once the default route carries, once.
     */
    @Test
    fun keepToOnDemandWhileTheStandbyCarriesKeepsCarryingThenReturns() {
        lateinit var pair: VirtualPair
        val standby = ScriptedStandby { pair.deadClientPorts += pair.clientPort() }
        standbyRun(standby = standby) { run ->
            pair = run.pair
            run.onStandby()
            run.pair.client.connection
                .changeStandbyLink(StandbyLink.OnDemand)
            run.pair.runFor(5.seconds)
            assertEquals(0, run.standby.releases, "the hold was released while the standby link carried")
            assertIs<SocketPin.Network>(run.carried.pin, "the change dropped the path that carries")
            assertIs<EdgeEnd.Open>(
                run.pair.client.connection
                    .end(),
            )
            run.returned()
            run.pair.runFor(1.seconds)
            assertEquals(1, run.standby.releases, "the hold was not released exactly once after the return")
            assertIs<EdgeEnd.Open>(
                run.pair.client.connection
                    .end(),
            )
        }
    }

    /** DefaultLinkOnly while a move onto the standby link is still being probed gives that move up: its socket is closed. */
    @Test
    fun keepToDefaultLinkOnlyGivesUpAMoveOntoTheStandbyNotYetCarrying() =
        standbyRun { run ->
            // The standby socket opens on the next port, whose path never answers: the move stays open, probing.
            run.pair.deadClientPorts += run.pair.clientPort() + 1
            run.pair.defaultDark = true
            run.pair.runUntil(within = 30.seconds) { run.pinned == 1 && run.pair.clientSockets == 2 }
            run.pair.client.connection
                .changeStandbyLink(StandbyLink.DefaultLinkOnly)
            run.pair.runFor(500.milliseconds())
            assertEquals(1, run.pair.secondsClosed, "the move onto the let-go standby link was kept")
            assertIs<SocketPin.Default>(run.carried.pin)
        }

    /** A change after the connection ended answers Ended and takes nothing. */
    @Test
    fun aChangeAfterTheEndIsANoOp() =
        standbyRun(options = STANDBY_OPTIONS.withStandbyLink(StandbyLink.OnDemand)) { run ->
            run.pair.client.connection
                .closeNow(QuicError.NoError)
            run.pair.runUntil {
                run.pair.client.connection
                    .end() is EdgeEnd.Ended
            }
            assertIs<StandbyLinkChange.Ended>(
                run.pair.client.connection
                    .changeStandbyLink(StandbyLink.KeepReady),
            )
            run.pair.runFor(1.seconds)
            assertEquals(0, run.standby.holds, "a hold was taken after the end")
        }

    /** The hold is released exactly once on every way a connection ends, a failed handshake included. */
    @Test
    fun theHoldIsReleasedOnEveryEndPath() {
        for (end in Ending.entries) {
            val standby = ScriptedStandby().apply { attach() }
            val start = if (end == Ending.HandshakeFails) PairStart.Started else PairStart.Established
            VirtualPair.with(
                STANDBY_OPTIONS.withIdleTimeout((IdleTimeout.After.of(5.seconds) as IdleTimeout.After.Made.Ok).timeout),
                standby = standby.source,
                start = start,
            ) { pair ->
                val run = StandbyRun(pair, standby)
                if (end == Ending.HandshakeFails) pair.stopServer()
                run.start(this)
                pair.runFor(100.milliseconds())
                assertEquals(1, standby.holds, "$end: no hold taken")
                when (end) {
                    Ending.Graceful -> launch { pair.client.connection.close(QuicError.NoError) }
                    Ending.Immediate -> pair.client.connection.closeNow(QuicError.NoError)
                    Ending.IdleTimeout -> pair.defaultDark = true
                    Ending.HandshakeFails -> Unit
                }
                pair.runUntil(within = 60.seconds) { standby.releases > 0 }
                pair.runFor(1.seconds)
                assertEquals(1, standby.releases, "$end: the hold was not released exactly once")
                run.stop()
            }
        }
    }

    /** The feed takes each ask once: one OnDemand, read again at every later input, lets the standby link go once. */
    @Test
    fun anAskReadAgainIsTakenOnce() =
        standbyRun { run ->
            val target = CountingTarget(ClientFeed(run.pair.client.connection, run.pair.client.parts))
            val watch = StandbyWatch(target, run.pair.feedTimer, this, testChoice()) { }
            watch.take(DefaultRoute.Link)
            run.pair.client.connection
                .changeStandbyLink(StandbyLink.OnDemand)
            repeat(3) { watch.take(DefaultRoute.Link) }
            assertEquals(1, target.unpins, "the same ask was taken again")
            watch.release()
        }

    /** Where the runtime holds no standby link, keeping one is refused typed and nothing changes. */
    @Test
    fun keepingAStandbyLinkWhereNoneCanBeHeldIsRefusedTyped() {
        val change = StandbyDoor.Shut(QuicStaysBecause.NoStandbyLink).change(StandbyLink.KeepReady)
        assertEquals<QuicRefusal>(QuicRefusal.Platform.StandbyLinkNotHeld, assertIs<StandbyLinkChange.Refused>(change).refusal)
        assertIs<StandbyLinkChange.Asked>(StandbyDoor.Shut(QuicStaysBecause.NoStandbyLink).change(StandbyLink.OnDemand))
    }

    /** A standby link the platform refused (a missing permission) is answered typed by a change, never asked. */
    @Test
    fun keepingAStandbyLinkThePlatformRefusedIsRefusedTyped() {
        val refused = QuicRefusal.Platform.StandbyLinkNotHeld
        val source = UntakenStandby(StandbyGrant.NotHeld)
        val door = StandbyDoor.Open(StandbyAsks(FeedWake(), StandbyLink.OnDemand), source)
        assertEquals<QuicRefusal>(refused, assertIs<StandbyLinkChange.Refused>(door.change(StandbyLink.KeepReady)).refusal)
        assertEquals(1L, door.asks.read().ticket, "a refused change was asked of the feed")
        assertIs<StandbyLinkChange.Asked>(door.change(StandbyLink.OnDemand))
    }

    private enum class Ending { Graceful, Immediate, IdleTimeout, HandshakeFails }

    private class CountingTarget(
        private val real: ClientFeed,
    ) : FeedTarget by real {
        var unpins = 0

        override fun unpinned() {
            unpins++
        }
    }

    private fun Int.milliseconds() = kotlin.time.Duration.parse("${this}ms")
}
