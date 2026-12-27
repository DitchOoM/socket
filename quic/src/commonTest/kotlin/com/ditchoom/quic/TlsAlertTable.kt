package com.ditchoom.quic

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.sansio.testkit.conformance.Case
import com.ditchoom.sansio.testkit.conformance.CaseId
import com.ditchoom.sansio.testkit.conformance.ConformanceTable
import com.ditchoom.sansio.testkit.conformance.Script
import com.ditchoom.sansio.testkit.conformance.Step
import com.ditchoom.sansio.testkit.conformance.WorkBudget
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.sentByPeer
import com.ditchoom.transport.sentHere
import com.ditchoom.transport.tls.ApplicationProtocol

/** How a connect that ended on one TLS alert fails, by who ended it: our TLS library (it refused the server) or the peer (it sent the alert). */
internal data class AlertOutcome(
    val weSent: String,
    val peerSent: String,
)

/**
 * The typed failure a QUIC connect reports for each alert of the IANA registry (RFC 8446 section 6, carried as
 * CRYPTO_ERROR 0x100 + alert by RFC 9001 section 4.8). The alert itself is BoringSSL's to send or withhold (the h3spec rows of `:quic-quiche`
 * forge the TLS records that make it send one, and hold it to the RFC's alert at both ends); what is ours is the mapping from the alert the connection ended with to the failure the caller handles:
 * a certificate alert our library closed with is [com.ditchoom.transport.Untrusted] (retrying the same trust fails the same
 * way), the peer's no_application_protocol is [com.ditchoom.transport.NoCommonProtocol], every other alert is a failed
 * handshake.
 */
internal class TlsAlertTable : ConformanceTable<AlertOutcome>("tls-alerts") {
    override val workBudget get() = WorkBudget(base = 16, perByte = 0)

    class Row(
        val id: CaseId.TlsAlert,
        val verdict: AlertOutcome,
        /** Why the stack deliberately maps this alert as it does where its meaning asks for more. */
        val notDone: String? = null,
    )

    private val dialed = Dialed.Target(Dial("example.test", 443))
    private val offered = listOf(ApplicationProtocol("h3"), ApplicationProtocol("hq-interop"))

    // Both sides' answers are the shared ones of the transport module (com.ditchoom.transport.sentHere / sentByPeer): what TCP says of the
    // same alert. QuicTlsAdviceTests holds the independent table of what each promises about trying again.
    private fun weClosed(alert: Int) = "Failure/Socket/Unreachable(${TlsAlert(alert).sentHere()} at example.test:443)"

    private fun peerClosed(alert: Int) =
        "Failure/Socket/Unreachable(${TlsAlert(alert).sentByPeer(TlsIoPhase.Handshake)} at example.test:443)"

    private fun untrusted(alert: Int) = "Failure/Socket/Untrusted(Alerted($alert))"

    private val noCommonProtocol = "Failure/Socket/NoCommonProtocol(offered=$offered)"

    private fun row(
        code: Int,
        name: String,
        weSent: String = weClosed(code),
        peerSent: String = peerClosed(code),
        notDone: String? = null,
    ) = Row(CaseId.TlsAlert(code, name), AlertOutcome(weSent, peerSent), notDone)

    val rows: List<Row> =
        listOf(
            row(0, "close_notify"),
            row(10, "unexpected_message"),
            row(20, "bad_record_mac"),
            row(22, "record_overflow"),
            row(40, "handshake_failure"),
            row(42, "bad_certificate", weSent = untrusted(42)),
            row(43, "unsupported_certificate", weSent = untrusted(43)),
            row(44, "certificate_revoked", weSent = untrusted(44)),
            row(45, "certificate_expired", weSent = untrusted(45)),
            row(46, "certificate_unknown", weSent = untrusted(46)),
            row(47, "illegal_parameter"),
            row(48, "unknown_ca", weSent = untrusted(48)),
            row(49, "access_denied"),
            row(50, "decode_error"),
            row(51, "decrypt_error"),
            row(
                70,
                "protocol_version",
                notDone =
                    "QUIC v1 carries TLS 1.3 alone (RFC 9001 section 4.2), so there is no older version to fall back to and the " +
                        "alert is one more failed handshake; ConnectionFailureReason.TlsProtocolMismatch means TLS spoken to a " +
                        "peer that is not TLS",
            ),
            row(
                71,
                "insufficient_security",
                notDone =
                    "the cipher and group sets are BoringSSL's fixed TLS 1.3 set, nothing a caller changes, so the alert is " +
                        "one more failed handshake and not a configuration failure with a type of its own",
            ),
            row(80, "internal_error"),
            row(86, "inappropriate_fallback"),
            row(90, "user_canceled"),
            row(109, "missing_extension"),
            row(110, "unsupported_extension"),
            row(112, "unrecognized_name"),
            row(113, "bad_certificate_status_response"),
            row(115, "unknown_psk_identity"),
            row(116, "certificate_required"),
            row(120, "no_application_protocol", peerSent = noCommonProtocol),
            row(121, "ech_required"),
        )

    override val cases: List<Case<AlertOutcome>> = rows.map { Case(it.id, Script(emptyList()), it.verdict) }

    override fun observe(
        case: Case<AlertOutcome>,
        steps: List<Step>,
    ): AlertOutcome {
        val code = rows.first { it.id == case.id }.id.code
        val we =
            QuicConnectionEnd.Closed.ByUs
                .App(QuicError.CryptoError(code))
                .dialFailure(offered, dialed)
        // The peer's alert as it travels: CRYPTO_ERROR 0x100 + alert in a CONNECTION_CLOSE, decoded by our transport-code reader.
        val wire = QuicError.fromTransportCode(0x100L + code)
        check(wire is QuicError.CryptoError && wire.tlsAlert == code) { "alert $code did not survive its wire code: $wire" }
        val peer =
            QuicConnectionEnd.Closed.ByPeer
                .Protocol(wire)
                .dialFailure(offered, dialed)
        return AlertOutcome(we.toString(), peer.toString())
    }
}
