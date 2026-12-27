package com.ditchoom.quic

import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.LedgerSuite
import com.ditchoom.sansio.testkit.conformance.ledger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The ledger of the IANA TLS Alerts registry (https://www.iana.org/assignments/tls-parameters/tls-parameters.xhtml#tls-parameters-6,
 * snapshot 2026-12-14): every assigned alert is a row of [TlsAlertTable]. Reserved values (21, 30, 41, 60, 100, 111, 114)
 * are not alerts a stack may send and are not ids.
 *
 * No external suite fits: tlsfuzzer and BoGo drive a TLS library's own state machine (which alert BoringSSL, OpenSSL or JSSE
 * sends for a bad record), and those libraries are not ours; the mapping above them is, and the registry is the one external list it is held to.
 */
internal class TlsAlertLedgerTest : LedgerSuite() {
    private val table = TlsAlertTable()

    override val tables: List<ConformanceTable<*>> = listOf(table)

    override val ledger =
        ledger("tls-alerts", pinned = IANA_ALERTS.map { (code, name) -> CaseId.TlsAlert(code, name) }) {
            for ((code, name) in IANA_ALERTS) inProcess("tls-alerts", CaseId.TlsAlert(code, name))
        }

    @Test
    fun everyRowThatIsNotDoneSaysWhy() {
        val notDone = table.rows.filter { it.notDone != null }
        assertTrue(notDone.size >= 2, "the deliberate gaps are listed, not forgotten: ${notDone.size}")
        assertEquals(emptyList(), notDone.filter { it.notDone!!.length < 40 }.map { it.id.source }, "a reason is a sentence")
    }

    @Test
    fun theCertificateAlertsAreExactlyTheOnesTheConnectRaceStopsOnForTheServersCertificate() {
        // QuicConnectRace treats these (and a few the peer sends) as "about the peer's identity": the typed failure for the six
        // our library sends agrees with it, so a race stopped on one reports Untrusted and not a failed handshake.
        val untrusted = table.rows.filter { it.verdict.weSent.startsWith("Failure/Socket/Untrusted") }.map { it.id.code }
        assertEquals(listOf(42, 43, 44, 45, 46, 48), untrusted)
    }

    private companion object {
        val IANA_ALERTS =
            listOf(
                0 to "close_notify",
                10 to "unexpected_message",
                20 to "bad_record_mac",
                22 to "record_overflow",
                40 to "handshake_failure",
                42 to "bad_certificate",
                43 to "unsupported_certificate",
                44 to "certificate_revoked",
                45 to "certificate_expired",
                46 to "certificate_unknown",
                47 to "illegal_parameter",
                48 to "unknown_ca",
                49 to "access_denied",
                50 to "decode_error",
                51 to "decrypt_error",
                70 to "protocol_version",
                71 to "insufficient_security",
                80 to "internal_error",
                86 to "inappropriate_fallback",
                90 to "user_canceled",
                109 to "missing_extension",
                110 to "unsupported_extension",
                112 to "unrecognized_name",
                113 to "bad_certificate_status_response",
                115 to "unknown_psk_identity",
                116 to "certificate_required",
                120 to "no_application_protocol",
                121 to "ech_required",
            )
    }
}
