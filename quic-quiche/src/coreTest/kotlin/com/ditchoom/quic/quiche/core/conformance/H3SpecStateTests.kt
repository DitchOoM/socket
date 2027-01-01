// Third-party notice: THIRD_PARTY_NOTICES/h3spec.md
package com.ditchoom.quic.quiche.core.conformance

import com.ditchoom.quic.quiche.core.inject.PacketInjector
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The 29 h3spec cases that no HTTP/3 code of ours answers and that [H3SPEC_TRANSPORT_ROWS] leave ([H3SPEC_PORTED_ROWS]),
 * and the 1-RTT rows of the first 15, played in every state a connection can be in when a peer's packet reaches it: fresh,
 * after a move to a second path, while a second path is being validated, after a move back, and closing. The verdict is the
 * same in all of them: a connection that has moved reads a forged packet as strictly as one that has not, and one that is
 * closing keeps the close it sent. Both ends are held to the rules RFC 9000 and 9001 put on both.
 */
internal class H3SpecStateTests {
    private fun cells(rows: List<PortedRow>): List<Triple<PortedRow, Peer, ConnState>> =
        rows.flatMap { row -> row.peers.flatMap { peer -> row.states.map { Triple(row, peer, it) } } }

    private fun observe(
        row: PortedRow,
        peer: Peer,
        state: ConnState,
    ): Observed = recordedBlocking { H3SpecPortedRowRunner.observe(row, peer, state) }

    private val allCells get() = cells(H3SPEC_PORTED_ROWS + H3SPEC_TRANSPORT_ONE_RTT_ROWS)

    /** Every row, at every end it binds, in [state]: one test a state, so that no test is five times the time of a connection's moves. */
    private fun everyRowGivesItsVerdictIn(state: ConnState) {
        val wrong =
            allCells.filter { (_, _, cellState) -> cellState == state }.mapNotNull { (row, peer, _) ->
                val observed = observe(row, peer, state)
                if (observed ==
                    row.expectedIn(state, peer)
                ) {
                    null
                } else {
                    "${row.id.source} | $peer | $state: $observed, wanted ${row.expectedIn(state, peer)}"
                }
            }
        assertTrue(wrong.isEmpty(), "rows that differ with the state or the end:\n" + wrong.joinToString("\n"))
    }

    @Test
    fun everyRowGivesItsVerdictInAFreshConnection() = everyRowGivesItsVerdictIn(ConnState.Fresh)

    @Test
    fun everyRowGivesItsVerdictAfterAMove() = everyRowGivesItsVerdictIn(ConnState.AfterMove)

    @Test
    fun everyRowGivesItsVerdictWhileASecondPathIsValidated() = everyRowGivesItsVerdictIn(ConnState.WhileValidating)

    @Test
    fun everyRowGivesItsVerdictAfterAMoveBack() = everyRowGivesItsVerdictIn(ConnState.AfterMoveBack)

    @Test
    fun everyRowGivesItsVerdictInAClosingConnection() = everyRowGivesItsVerdictIn(ConnState.Closing)

    /** The tests by state are all the states there are, and their cells add up to the cells the one test had. */
    @Test
    fun theTestsByStateAreEveryCellOfEveryState() {
        val tested = setOf(ConnState.Fresh, ConnState.AfterMove, ConnState.WhileValidating, ConnState.AfterMoveBack, ConnState.Closing)
        assertEquals(ConnState.entries.toSet(), tested, "a state with no test of its own")
        assertEquals(allCells.size, tested.sumOf { state -> allCells.count { it.third == state } }, "a cell of no tested state")
    }

    /** The rows that do not bind a client are the ones a server may legally send; there, the client reads the frame and goes on. */
    @Test
    fun aClientThatReadsAFrameAServerMaySendGoesOnWithItsConnection() {
        val exempt = H3SPEC_PORTED_ROWS.filter { it.client is ClientDuty.Exempt && (it.client.reason is ClientExemption.LegalFromAServer) }
        assertEquals(2, exempt.size, "the frames a server may send a client: NEW_TOKEN and HANDSHAKE_DONE")
        val closed =
            exempt
                .flatMap { row ->
                    row.states.map { state -> Triple(row, state, observe(row, Peer.Client, state)) }
                }.filter { (_, state, observed) ->
                    when (state) {
                        ConnState.Closing -> observed != Observed.KeepsItsClose(CLOSING_APPLICATION_CODE)
                        else -> observed is Observed.WireClose || observed is Observed.SilentClose
                    }
                }
        assertTrue(
            closed.isEmpty(),
            "a client closed on a frame RFC 9000 lets a server send:\n" +
                closed.joinToString("\n") { "${it.first.id.source} ${it.second}: ${it.third}" },
        )
    }

    /** A row that exempts the client says why, and what it exempts is exactly what the RFC lets the other end do. */
    @Test
    fun everyRowThatSkipsTheClientNamesTheRuleThatLetsItSkip() {
        val skipped = H3SPEC_PORTED_ROWS.filter { it.client is ClientDuty.Exempt }
        assertEquals(
            listOf("RFC 9000 §19.7", "RFC 9000 §19.20", "RFC 9001 §4.1: only a client sends 0-RTT, a server reads it"),
            skipped.map {
                when (val reason = (it.client as ClientDuty.Exempt).reason) {
                    is ClientExemption.LegalFromAServer -> reason.rfc
                    is ClientExemption.ServerOnlyRule -> reason.rfc
                }
            },
        )
    }

    /**
     * The red half: with the forged packet made useless (no key opens it, or the hello left as it was) no row lands on its
     * verdict, at either end. So no row passes for a reason other than its forged packet. (A closing connection keeps its close
     * whatever arrives, so that state is not part of this.)
     */
    @Test
    fun withoutAWorkingForgedPacketNoRowIsGreenAtEitherEnd() {
        val green =
            H3SPEC_PORTED_ROWS.flatMap { row ->
                row.peers.mapNotNull { peer ->
                    val observed = recordedBlocking { H3SpecPortedRowRunner.observe(row, row.broken(), peer, ConnState.Fresh) }
                    if (observed == row.pinnedFor(peer)) "${row.id.source} | $peer: $observed" else null
                }
            }
        assertTrue(green.isEmpty(), "rows that do not need their forged packet:\n" + green.joinToString("\n"))
    }

    /** The forged packet is the 1-RTT one in the states of a connection that moved, too: a broken one is no verdict there either. */
    @Test
    fun aBrokenPacketIsNoVerdictInAMovedConnectionEither() {
        val oneRtt = H3SPEC_STATE_ROWS.filter { (it.forge as PortedForge.InPacket).level == PacketInjector.Level.OneRtt }
        val green =
            oneRtt.flatMap { row ->
                listOf(ConnState.AfterMove, ConnState.WhileValidating, ConnState.AfterMoveBack).mapNotNull { state ->
                    val observed = recordedBlocking { H3SpecPortedRowRunner.observe(row, row.broken(), Peer.Server, state) }
                    if (observed == row.pinned) "${row.id.source} | $state: $observed" else null
                }
            }
        assertTrue(green.isEmpty(), "rows that do not need their forged packet after a move:\n" + green.joinToString("\n"))
    }

    @Test
    fun twentyNineRowsEachWithItsOwnId() {
        assertEquals(29, H3SPEC_PORTED_ROWS.size)
        assertEquals(29, H3SPEC_PORTED_ROWS.map { it.id }.toSet().size)
        assertTrue(H3SPEC_PORTED_ROWS.none { it.id in H3SPEC_TRANSPORT_ROWS.map { row -> row.id } }, "a case has one row")
    }
}
