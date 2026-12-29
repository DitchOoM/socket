package com.ditchoom.quic.quiche.core.loop

import com.ditchoom.io.datagram.PeerKey
import com.ditchoom.quic.quiche.StubQuicheApi
import com.ditchoom.quic.quiche.core.conn.ConnWork
import com.ditchoom.quic.quiche.core.conn.Inside
import com.ditchoom.quic.quiche.core.conn.moveWantedWork
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.path.MoveWanted
import com.ditchoom.quic.quiche.core.path.SocketAsk
import com.ditchoom.quic.quiche.core.testing.ConnRig
import com.ditchoom.quic.quiche.core.testing.FakeIo
import com.ditchoom.quic.quiche.core.time.RttPrior
import com.ditchoom.quic.quiche.core.udp.Beside
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.trace.TraceEvent
import com.ditchoom.trace.TraceSink
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * A move given up is the connection's decision, recorded in its flight as it is made; closing the move's socket is the
 * loop's, asked as loop work and run in its next pass. A flight read handed to the connection while the turn that gives
 * the move up is inside runs in that turn, so it can show the move given up while its socket is still open: whoever
 * waits for the close waits for the socket's close, not for the mark. On a [ConnRig] whose asks are loop work on its
 * endpoint, as a connect wires them, over an io whose second socket is still being made when the move is given up.
 */
class AbandonedMoveCloseOrderTests {
    @Test
    fun aFlightReadInTheTurnThatGivesAMoveUpPrecedesTheLoopsCloseOfItsSocket() =
        recordedBlocking {
            val io =
                FakeIo().apply {
                    besideAnswer = Beside.Arriving
                    settleAnswer = Beside.Arriving
                }
            val api = StubQuicheApi().apply { availableDcids = SPARE_IDS }
            val read = FlightRead(io)
            lateinit var rig: ConnRig
            rig =
                ConnRig(
                    api,
                    io = io,
                    ask = { ask ->
                        when (ask) {
                            is SocketAsk.OpenBeside ->
                                rig.loop.move(rig.endpoint, ask.ticket, ask.wanted.bind, ask.wanted.prior, ask.wanted.network)
                            is SocketAsk.Promote -> rig.loop.promote(rig.endpoint, ask.ticket, ask.left)
                            is SocketAsk.KeepBeside -> rig.loop.keepBeside(rig.endpoint, ask.ticket)
                            is SocketAsk.CloseBeside -> {
                                rig.loop.closeBeside(rig.endpoint, ask.ticket)
                                // A caller's flight read arrives while the turn giving the move up is still inside.
                                rig.conn.submit(read)
                            }
                        }
                    },
                )
            rig.pass(0)
            rig.conn.submit(moveWantedWork(MoveWanted(OTHER, RttPrior.CONFIGURED)))
            rig.pass(0)
            rig.pass(0)
            assertEquals(1, io.openedAs.size, "precondition: the loop is making the move's socket")

            rig.pass(GIVEN_UP)
            assertTrue("Abandoned" in read.marks, "precondition: the read ran in the turn that gave the move up: ${read.marks}")
            assertEquals(0, read.closedWhenRead, "the read saw the move given up after the loop closed its socket")
            assertEquals(0, io.secondsClosed, "the loop closed the move's socket in the pass that gave the move up")

            rig.pass(GIVEN_UP)
            assertEquals(1, io.secondsClosed, "the loop's next pass left the given-up move's socket open")
        }

    /** A flight read, as a caller's dump is: the path marks it saw, and how many second sockets [io] had closed then. */
    private class FlightRead(
        private val io: FakeIo,
    ) : ConnWork() {
        val marks = ArrayList<String>()
        var closedWhenRead = UNREAD

        override fun run(inside: Inside) {
            inside.dump(TraceSink { event -> if (event is TraceEvent.PathState) marks += event.phase })
            closedWhenRead = io.secondsClosed
        }

        override fun gone(end: ConnEnd) = Unit
    }

    private companion object {
        const val SPARE_IDS = 4L
        const val UNREAD = -1

        /** Past the ask's abandonment bound: the loop never finished making the socket. */
        val GIVEN_UP = 10.seconds.inWholeNanoseconds
        val OTHER = PeerKey.v4(0, 0x7F000002L)
    }
}
