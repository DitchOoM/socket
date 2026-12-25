package com.ditchoom.quic.quiche.core.conformance

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.quiche.DEFAULT_PATH_LATENCY
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.sansio.testkit.conformance.script
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The 44 h3spec cases that probe QUIC transport and TLS behaviour, in process: a real quiche client and server on virtual time,
 * the client's packets rewritten by the packet injector into the malformed ones h3spec sends (RFC 9000 §7.4, §12.4, §17.2,
 * §17.3.1, §18.2, RFC 9001 §6, §8), and what the server did read back from quiche's own `local_error` and from the datagrams it
 * sent. The first 15 are [H3SPEC_TRANSPORT_ROWS]; the 29 more are [H3SPEC_PORTED_ROWS], also played in every connection state
 * and against our client ([H3SpecStateTests]).
 *
 * A row holds the stack to what the RFC requires where quiche, as `quic-quiche/patches/` patches it, conforms; a row
 * the stack still fails pins what quiche does, and the ledger records it as a
 * [com.ditchoom.sansio.testkit.conformance.Deviation] (those are exactly the cases `h3spec` fails on our server,
 * `expected-failures.txt`). A deviating row whose behaviour starts to match the RFC fails as stale. A row's script is the one thing the peer does that is data:
 * a path-latency passes while its forged flight crosses; the forged packets themselves are the row's [Tamper].
 *
 * Runs on every target the engine does (JVM, Android, Apple, Linux): the injector's crypto is buffer-crypto.
 */
internal class H3SpecTransportTable : ConformanceTable<Observed>("h3spec-transport") {
    // A row has no bytes: it costs its one step and the datagrams that crossed (most: 5), so 16 is a handshake that doubled.
    override val workBudget get() = WorkBudget(base = 16, perByte = 0)

    override val cases: List<Case<Observed>> =
        H3SPEC_TRANSPORT_ROWS.map { Case(it.id, script { advance(DEFAULT_PATH_LATENCY) }, it.pinned) } +
            H3SPEC_PORTED_ROWS.map { Case(it.id, script { advance(DEFAULT_PATH_LATENCY) }, it.pinned) }

    override fun observe(
        case: Case<Observed>,
        steps: List<Step>,
    ): Observed {
        val ported = H3SPEC_PORTED_ROWS.firstOrNull { it.id == case.id }
        if (ported != null) {
            val observed = recordedBlocking { H3SpecPortedRowRunner.observe(ported, Peer.Server, ConnState.Fresh) }
            check(ported.conforms || observed != ported.required) { stale(ported.rfc, observed) }
            return observed
        }
        val row = H3SPEC_TRANSPORT_ROWS.first { it.id == case.id }
        val observed = recordedBlocking { H3SpecTransportRowRunner.observe(row.tamper) }
        check(row.conforms || observed != row.required) { stale(row.rfc, observed) }
        return observed
    }

    private fun stale(
        rfc: String,
        observed: Observed,
    ) = "stale: the stack now does what $rfc requires ($observed); take the case out of expected-failures.txt and the ledger's deviations"

    /**
     * The red half of red-then-green: with the forged packet made useless (the ClientHello left fine, or the packet corrupted
     * so no key opens it) no row lands on what it pins. So no row passes for a reason other than its packet.
     */
    @Test
    fun withoutAWorkingForgedPacketEveryRowIsRed() {
        val unexpected =
            H3SPEC_TRANSPORT_ROWS.filter { row ->
                recordedBlocking { H3SpecTransportRowRunner.observe(row.tamper.broken()) } == row.pinned
            }
        assertTrue(unexpected.isEmpty(), "rows that do not need their forged packet:\n" + unexpected.joinToString("\n") { it.id.source })
    }

    /** The typed error behind a close is the sealed one the RFC's code names, not a bare number. */
    @Test
    fun theErrorAClosedConnectionReportsIsTheTypedOneItsCodeNames() {
        assertIs<QuicError.TransportParameterError>(H3SpecTransportRowRunner.typed(TransportCode.TRANSPORT_PARAMETER_ERROR))
        assertIs<QuicError.FrameEncodingError>(H3SpecTransportRowRunner.typed(TransportCode.FRAME_ENCODING_ERROR))
        assertIs<QuicError.ProtocolViolation>(H3SpecTransportRowRunner.typed(TransportCode.PROTOCOL_VIOLATION))
    }

    /** Fifteen rows, one id each. */
    @Test
    fun fifteenRowsEachWithItsOwnId() {
        assertEquals(15, H3SPEC_TRANSPORT_ROWS.size)
        assertEquals(15, H3SPEC_TRANSPORT_ROWS.map { it.id }.toSet().size)
    }
}
