package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.quic.quiche.PathKey
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.testing.TEST_NETWORK
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.quic.quiche.core.udp.ReceiveBatchResult
import com.ditchoom.quic.quiche.core.udp.Reopened
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import com.ditchoom.quic.quiche.core.udp.Thrown
import com.ditchoom.quic.quiche.core.udp.UdpError
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Every state of an endpoint's carriage crossed with every event the loop hands it, on a counting poller and a [FakeIo]:
 * - at the end, once the endpoint left, every poller add has its remove and every slot it took is free exactly once;
 * - an answer naming a ticket the carriage does not hold changes nothing;
 * - an event of the same kind a second time changes nothing more;
 * - only the carrying socket's end ends the connection.
 */
class CarriageTableTests {
    private enum class State { One, Opening, Two, Draining, Lent, Dead, Left }

    private enum class Event(
        val repeatable: Repeat,
    ) {
        OpenBeside(Repeat.Replaces),
        Promote(Repeat.NoMore),
        PromoteStale(Repeat.NoMore),
        CloseSecond(Repeat.NoMore),
        CloseStale(Repeat.NoMore),
        Rehome(Repeat.Replaces),
        RehomeBesideRefused(Repeat.Replaces),
        RehomeCarryingRefused(Repeat.Replaces),
        RehomeCarryingKept(Repeat.Replaces),
        BesideLost(Repeat.NoMore),
        DrainOver(Repeat.NoMore),
        CarryingDies(Repeat.NoMore),
        Leave(Repeat.NoMore),
    }

    /** Whether a second event of the kind is the same event again, or a new ask that replaces the first. */
    private enum class Repeat { NoMore, Replaces }

    private class Cell(
        val state: State,
    ) {
        val poller = TokenCountingPoller()
        val io = FakeIo()
        val rig =
            ConnRig(
                io = io,
                poller = poller,
                ownership = if (state == State.Lent) SocketOwnership.Lent else SocketOwnership.Owned,
            )
        private var at = 0L

        init {
            passes(1)
            when (state) {
                State.One, State.Lent -> Unit
                State.Opening -> {
                    io.besideAnswer = Beside.Arriving
                    io.settleAnswer = Beside.Arriving
                    rig.loop.move(rig.endpoint, ASKED, BIND, RttPrior.CONFIGURED, TEST_NETWORK)
                    passes(1)
                }
                State.Two, State.Dead -> {
                    io.besideAnswer = Beside.Opened(LOCAL)
                    rig.loop.move(rig.endpoint, ASKED, BIND, RttPrior.CONFIGURED, TEST_NETWORK)
                    passes(1)
                    // The carrying socket dies in the pass the event is handed in, so the event meets the dead state.
                    if (state ==
                        State.Dead
                    ) {
                        rig.endpoint.ioThrew(Thrown(IOException("carrying socket gone")), Via.Carrying, rig.loop.poller, rig.loop)
                    }
                }
                State.Draining -> {
                    io.besideAnswer = Beside.Opened(LOCAL)
                    rig.loop.move(rig.endpoint, ASKED, BIND, RttPrior.CONFIGURED, TEST_NETWORK)
                    passes(1)
                    rig.loop.promote(rig.endpoint, ASKED)
                    passes(1)
                }
                State.Left -> {
                    rig.conn.endWithLoop(ConnEnd.Released)
                    passes(SETTLE)
                }
            }
        }

        fun hand(
            event: Event,
            passes: Int = SETTLE,
        ) {
            when (event) {
                Event.OpenBeside -> rig.loop.move(rig.endpoint, ASKED.next(), BIND, RttPrior.CONFIGURED, TEST_NETWORK)
                Event.Promote -> rig.loop.promote(rig.endpoint, ASKED)
                Event.PromoteStale -> rig.loop.promote(rig.endpoint, STALE)
                Event.CloseSecond -> rig.loop.closeSecond(rig.endpoint, ASKED)
                Event.CloseStale -> rig.loop.closeSecond(rig.endpoint, STALE)
                Event.Rehome -> rig.rehome()
                Event.RehomeBesideRefused -> {
                    io.reopenSecondAnswer = Reopened.Refused(Thrown(IOException("no network for the second")))
                    rig.rehome()
                }
                Event.RehomeCarryingRefused -> {
                    io.reopenAnswer = Reopened.Refused(Thrown(IOException("no network for the carrying")))
                    rig.rehome()
                }
                Event.RehomeCarryingKept -> {
                    io.reopenAnswer = Reopened.Kept(Thrown(IOException("no network for the carrying")))
                    rig.rehome()
                }
                Event.BesideLost -> {
                    io.secondReceiveAnswer = ReceiveBatchResult.Failed(UdpError.SocketClosed)
                    rig.endpoint.readable(Via.Probing)
                }
                Event.DrainOver -> rig.endpoint.ask(BesideEvent.DrainOver(SocketTicket.FIRST), rig.loop.poller, rig.loop)
                Event.CarryingDies ->
                    rig.endpoint.ioThrew(
                        Thrown(IOException("carrying socket gone")),
                        Via.Carrying,
                        rig.loop.poller,
                        rig.loop,
                    )
                Event.Leave -> rig.conn.endWithLoop(ConnEnd.Released)
            }
            passes(passes)
        }

        fun passes(count: Int) {
            repeat(count) { rig.pass(++at) }
        }

        /** What the carriage did to the poller, the io and the connection so far. */
        fun seen(): String =
            "added=${poller.added} removed=${poller.removed} opened=${io.openedAs} secondsClosed=${io.secondsClosed} " +
                "reopens=${io.reopens} secondReopens=${io.secondReopens} promotes=${io.promotes} ended=${rig.sink.ended.map {
                    it::class
                        .simpleName
                }}"

        /** The endpoint leaves; every add has its remove and every slot it took is free once. */
        fun assertLeftClean(label: String) {
            rig.conn.endWithLoop(ConnEnd.Released)
            passes(SETTLE)
            val tokens = poller.added.toSet()
            for (token in tokens) {
                assertEquals(
                    poller.added.count { it == token },
                    poller.removed.count { it == token },
                    "$label: token $token's adds and removes differ: ${seen()}",
                )
            }
            val seated = tokens.map { rig.loop.seat(LoopSlot.Second(rig.endpoint)) }
            assertEquals(tokens, seated.toSet(), "$label: a slot was kept or given back twice; seated again $seated: ${seen()}")
        }
    }

    @Test
    fun everyStateLeavesCleanAfterEveryEvent() {
        for (state in State.entries) {
            for (event in Event.entries) {
                val cell = Cell(state)
                cell.hand(event)
                cell.assertLeftClean("$state then $event")
            }
            Cell(state).assertLeftClean("$state then nothing")
        }
    }

    @Test
    fun anAnswerNamingAnotherTicketChangesNothing() {
        for (state in State.entries) {
            for (event in listOf(Event.PromoteStale, Event.CloseStale)) {
                val handed = Cell(state).apply { hand(event) }
                val control = Cell(state).apply { passes(SETTLE) }
                assertEquals(control.seen(), handed.seen(), "$state then $event")
            }
        }
    }

    @Test
    fun aSecondEventOfTheSameKindChangesNothing() {
        for (state in State.entries) {
            for (event in Event.entries.filter { it.repeatable == Repeat.NoMore }) {
                val once = Cell(state).apply { hand(event) }.also { it.passes(SETTLE) }
                val twice = Cell(state).apply { hand(event) }.also { it.hand(event) }
                assertEquals(once.seen(), twice.seen(), "$state then $event twice")
            }
        }
    }

    /** Only the carrying socket's end ends the connection: no second socket's failure, refusal or answer does. */
    @Test
    fun onlyTheCarryingSocketsEndEndsTheConnection() {
        val ending = setOf(Event.CarryingDies, Event.RehomeCarryingRefused, Event.Leave)
        for (state in listOf(State.One, State.Opening, State.Two, State.Draining, State.Lent)) {
            for (event in Event.entries.filter { it !in ending }) {
                val cell = Cell(state).apply { hand(event) }
                assertEquals(emptyList(), cell.rig.sink.ended, "$state then $event ended the connection: ${cell.seen()}")
            }
        }
    }

    /**
     * A reopen the platform refused, with the old socket still open, closes nothing and ends nothing, in every state: the
     * second socket stays as it was, and the carrying one is read again.
     */
    @Test
    fun aRefusedReopenThatKeptTheOldSocketClosesNothing() {
        for (state in listOf(State.One, State.Opening, State.Two, State.Draining)) {
            val cell = Cell(state)
            val closedBefore = cell.io.secondsClosed
            val addedBefore = cell.poller.added.size
            cell.hand(Event.RehomeCarryingKept, passes = 1)
            assertEquals(emptyList(), cell.rig.sink.ended, "$state: ${cell.seen()}")
            assertEquals(0, cell.io.closes, "$state closed the io: ${cell.seen()}")
            assertEquals(closedBefore, cell.io.secondsClosed, "$state closed the second socket: ${cell.seen()}")
            // A move's carrying socket is leaving and is never reopened (CarriageRehome): nothing was asked, so nothing was kept.
            if (state != State.Two) {
                assertTrue(cell.poller.added.size > addedBefore, "$state did not poll the kept carrying socket again: ${cell.seen()}")
            }
        }
    }

    /** A carrying socket that dies, or cannot be reopened, closes the second socket in the same pass. */
    @Test
    fun aCarryingSocketsEndClosesTheSecondAtOnce() {
        for ((state, event) in listOf(
            State.Two to Event.CarryingDies,
            State.Draining to Event.CarryingDies,
            State.Draining to Event.RehomeCarryingRefused,
            State.Opening to Event.CarryingDies,
            State.Opening to Event.RehomeCarryingRefused,
        )) {
            val cell = Cell(state)
            cell.hand(event, passes = 1)
            assertEquals(1, cell.io.secondsClosed, "$state then $event: the second socket was not closed in that pass: ${cell.seen()}")
        }
    }

    /** A drain ends only on its own left socket's ticket, and closes that socket once; a promotion keeps it open. */
    @Test
    fun aDrainEndsOnlyOnItsOwnTicketAndClosesTheLeftSocketOnce() {
        val promoted = Cell(State.Draining)
        assertEquals(0, promoted.io.secondsClosed, "the left socket was closed at the promotion: ${promoted.seen()}")
        val stale =
            Cell(State.Draining)
                .apply {
                    rig.endpoint.ask(BesideEvent.DrainOver(STALE), rig.loop.poller, rig.loop)
                }.also { it.passes(SETTLE) }
        assertEquals(0, stale.io.secondsClosed, "a stale drain's end closed the left socket: ${stale.seen()}")
        val over = Cell(State.Draining).apply { hand(Event.DrainOver) }
        assertEquals(1, over.io.secondsClosed, "the drain's end did not close the left socket: ${over.seen()}")
    }

    /**
     * A promotion handled past the close point starts no drain: no bound is armed and the left socket is closed in that
     * step, nothing it holds mattering now.
     */
    @Test
    fun aPromotionPastTheClosePointClosesTheLeftSocketAtOnce() {
        val cell = Cell(State.Two)
        cell.rig.conn.endWithLoop(ConnEnd.Released)
        val armed =
            cell.rig.loop.port
                .deadlinesMade()
        cell.rig.endpoint.promote(cell.rig.loop.poller, cell.rig.loop, ASKED)
        assertEquals(1, cell.io.promotes, "the promotion was not taken: ${cell.seen()}")
        assertEquals(
            armed,
            cell.rig.loop.port
                .deadlinesMade(),
            "a drain's bound was armed past the close point",
        )
        assertEquals(1, cell.io.secondsClosed, "the left socket outlived a promotion past the close point: ${cell.seen()}")
    }

    @Test
    fun aLentSocketNeverOpensASecond() {
        val cell = Cell(State.Lent)
        cell.io.besideAnswer = Beside.Opened(LOCAL)
        cell.hand(Event.OpenBeside)
        assertEquals(emptyList(), cell.io.openedAs, "a socket was opened beside a lent one")
        assertTrue(cell.poller.added.toSet() == setOf(cell.rig.endpoint.token), "a lent endpoint took a second slot: ${cell.seen()}")
    }

    private companion object {
        /** Passes after each event: enough for an ended connection's endpoint to leave its loop. */
        const val SETTLE = 20
        val ASKED = SocketTicket.FIRST.next()
        val STALE = SocketTicket(9)
        val BIND = PathKey(4, 0, 0L, 0L)
        val LOCAL = PathKey(4, 50_001, 0L, 0x7F000001L)
    }
}
