package com.ditchoom.quic

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureFacts
import com.ditchoom.outcome.FailureFacts.Retry
import com.ditchoom.outcome.Rejected
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.transport.HeardAlert
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsFault
import com.ditchoom.transport.TlsLoss
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.sentByPeer
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs

/**
 * What a QUIC connect that ended on one TLS alert promises about trying again. The rows are this test's own copy of the rule (the
 * same as TCP's `TlsAlertContractTests`), so an alert moved in the one table is a row to defend here.
 */
@OptIn(ExperimentalSansIoApi::class)
class QuicTlsAdviceTests {
    private val dialed = Dialed.Target(Dial("example.test", 443))
    private val offered = listOf(ApplicationProtocol("h3"))

    private val refusedForGood = listOf(10, 22, 40, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 70, 71, 86, 109, 110, 112, 113, 116)
    private val mayPass = listOf(20, 80, 90, 115, 200)

    private fun peerSent(alert: Int) =
        QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.fromTransportCode(0x100L + alert)).dialFailure(offered, dialed)

    private fun weSent(alert: Int) = QuicConnectionEnd.ByASide.ByLocal(QuicError.CryptoError(alert)).dialFailure(offered, dialed)

    @Test
    fun anAlertThePeerSentSaysWhatTheTableSays() {
        for (alert in refusedForGood + mayPass) {
            val dial = assertIs<Unreachable>(peerSent(alert), "alert $alert")
            val fault = assertIs<TlsFault.RefusedByPeer>(dial.why, "alert $alert")
            assertEquals(TlsAlert(alert), fault.alert)
            val expected: Retry = if (alert in refusedForGood) Retry.NotAsIs else Retry.Transient
            assertEquals<Retry>(expected, dial.retry, "peer alert $alert")
        }
    }

    @Test
    fun anAlertThisSideSentSaysWhatTheTableSaysToo() {
        for (alert in refusedForGood + mayPass) {
            val expected: Retry = if (alert in refusedForGood) Retry.NotAsIs else Retry.Transient
            when (val dial = weSent(alert)) {
                // A certificate our library refused is the trust failure: never worth another try.
                is Untrusted -> assertEquals(true, alert in listOf(42, 43, 44, 45, 46, 48), "alert $alert")
                is Unreachable -> assertEquals<Retry>(expected, (dial as FailureFacts).retry, "local alert $alert")
                else -> error("alert $alert: $dial")
            }
        }
    }

    /** Every byte is an alert: the peer's, as a CONNECTION_CLOSE of 0x100 + alert, comes out as that refusal with the table's advice. */
    @Test
    fun everyAlertByteComesOutTheSameAsTcpSaysIt() {
        for (number in 1..255) {
            if (number == 120) continue
            val dial = assertIs<Unreachable>(peerSent(number), "alert $number")
            val fault = assertIs<TlsFault.RefusedByPeer>(dial.why, "alert $number")
            assertEquals(TlsAlert(number), fault.alert)
            assertEquals<Retry>(TlsAlert(number).retryAfter(com.ditchoom.transport.TlsIoPhase.Handshake), dial.retry, "alert $number")
            assertEquals(TlsAlert(number).sentByPeer(com.ditchoom.transport.TlsIoPhase.Handshake), fault, "alert $number")
        }
    }

    /** The peer's alert is no verdict that ends a session while the peer is not known: a connect answers no [Rejected] for any byte. */
    @Test
    fun noAlertOfThePeerRejectsAConnect() {
        for (number in 1..255) assertFalse(peerSent(number) is Rejected, "alert $number: ${peerSent(number)}")
    }

    /** The refusal of our certificate by the server we checked: whether it came inside the dial or after it, a session decides the same. */
    @Test
    fun aRefusedClientCertificateIsDecidedAlikeInTheDialAndAfterIt() {
        fun decided(end: Failure) = Reconnect.Exponential.decide(end, 1, Nanos(0)).fold({ "gives up" }, { "dials" })
        for (number in listOf(42, 43, 44, 45, 46, 48, 49, 116)) {
            val refused = QuicConnectionEnd.Refused.ClientCertificate(TlsAlert(number), "")
            val inTheDial = refused.dialFailure(offered, dialed)
            assertEquals("gives up", decided(refused.asEnd()), "alert $number, open")
            assertEquals("gives up", decided(inTheDial), "alert $number, in the dial")
            assertEquals(refused.asEnd().toString(), inTheDial.toString())
        }
    }

    /** On an open connection the refusal of our certificate ends a stream as TCP ends a link: for good, naming the alert. */
    @Test
    fun aRefusedClientCertificateEndsAStreamForGoodAsOnTcp() {
        for (number in listOf(42, 43, 44, 45, 46, 48, 49, 116)) {
            val end = assertIs<End.Lost>(QuicConnectionEnd.Refused.ClientCertificate(TlsAlert(number), "").asEnd(), "alert $number")
            assertEquals<Retry>(Retry.NotAsIs, end.retry, "alert $number")
            assertEquals(TlsAlert(number), assertIs<HeardAlert.Told>(TlsLoss.alertOf(end.why)).alert)
        }
        // The peer's close as it came, not known to be the server's word, is the ordinary close.
        assertIs<End.PeerClosed>(QuicConnectionEnd.ByASide.ByPeerTransport(QuicError.fromTransportCode(0x100L + 116)).asEnd())
    }
}
