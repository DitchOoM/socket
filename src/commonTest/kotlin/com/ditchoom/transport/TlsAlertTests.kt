@file:OptIn(InternalSocketApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dial
import com.ditchoom.address.Dialed
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossKind
import com.ditchoom.outcome.Retry
import com.ditchoom.outcome.retry
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.call.Repeat
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.TlsVersion
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * The one table of TLS alerts: what each number is called, whether trying again can help, and what the call layers do with it. The
 * rows are this test's own copy of the rule (RFC 8446 section 6 and RFC 5246 section 7.2), so a row moved in the code is a row to defend.
 */
class TlsAlertTests {
    private val refusedForGood =
        mapOf(
            10 to "unexpected_message",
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
            116 to "certificate_required",
            120 to "no_application_protocol",
        )

    /** The test's own copy of every alert whose same call fails again (RFC 8446 section 6, RFC 5246 section 7.2); every other byte promises nothing. */
    private val refusedForGoodNumbers =
        setOf(10, 22, 30, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 50, 51, 60, 70, 71, 86, 100, 109, 110, 111, 112, 113, 114, 116, 120)

    /** The alerts that say that what this side sent makes no sense: nobody can change that from outside. */
    private val weBrokeTls = setOf(10, 47, 50, 109, 110)

    /** The test's own copy of what the peer says with [number] in a handshake. */
    private fun saidInAHandshake(number: Int): FailureKind =
        when (number) {
            in aboutOurCertificate -> FailureKind.loginNeeded
            in weBrokeTls -> FailureKind.unexpected
            in refusedForGoodNumbers -> FailureKind.declined
            else -> FailureKind.noConnection
        }

    /** The alerts about the certificate of the side they are sent to: the only ones that say anything about the next connection once one was open. */
    private val aboutOurCertificate = setOf(42, 43, 44, 45, 46, 48, 49, 116)

    private val mayPass = mapOf(20 to "bad_record_mac", 80 to "internal_error", 90 to "user_canceled", 115 to "unknown_psk_identity")

    @Test
    fun anAlertThatMeansTheSameCallFailsAgainSaysNotAsIs() {
        for ((number, name) in refusedForGood) {
            assertEquals(name, TlsAlert(number).label)
            assertEquals(saidInAHandshake(number), TlsAlert(number).kindIn(TlsIoPhase.Handshake), name)
            assertEquals<Retry>(Retry.NotAsIs, TlsAlert(number).kindIn(TlsIoPhase.Handshake).retry, name)
        }
    }

    @Test
    fun anAlertThatMayPassSaysThatThereIsNoConnection() {
        for ((number, name) in mayPass) {
            assertEquals(name, TlsAlert(number).label)
            for (phase in TlsIoPhase.entries) {
                assertEquals<FailureKind>(
                    FailureKind.noConnection,
                    TlsAlert(number).kindIn(phase),
                    "$name, $phase",
                )
            }
        }
    }

    /** A number no RFC lists stays the number it was; it promises nothing, so it never says the same call fails again. */
    @Test
    fun anUnlistedNumberIsKeptAsANumber() {
        assertEquals("alert 200", TlsAlert(200).label)
        assertEquals(200, TlsAlert(200).number)
        for (phase in TlsIoPhase.entries) assertEquals<FailureKind>(FailureKind.noConnection, TlsAlert(200).kindIn(phase))
    }

    /** An alert is one byte: the JDK prints it signed (200 as -56), and it is the same alert. */
    @Test
    fun anAlertIsOneByte() {
        assertEquals(200, TlsAlert(-56).number)
        assertEquals(TlsAlert(200), TlsAlert(-56))
        assertEquals(255, TlsAlert(255).number)
    }

    /** The platform's words that name no alert are said so: never a guess. */
    @Test
    fun wordsThatNameNoAlertAreNotTold() {
        assertEquals(HeardAlert.NotTold, HeardAlert.named("handshake failed"))
        assertEquals(HeardAlert.NotTold, HeardAlert.numbered(300))
        assertEquals(TlsAlert(48), assertIs<HeardAlert.Told>(HeardAlert.named("unknown_ca")).alert)
    }

    /** A peer's close_notify is the peer going away, no refusal; any other alert is the refusal, with the phase it came in. */
    @Test
    fun aPeersCloseIsNotARefusal() {
        assertIs<TlsFault.HandshakeFailed>(TlsAlert.CloseNotify.sentByPeer(TlsIoPhase.Handshake))
        assertIs<TlsFault.IoFailed>(TlsAlert.CloseNotify.sentByPeer(TlsIoPhase.Read))
        assertEquals(
            TlsFault.RefusedByPeer(TlsAlert.UnknownCa, TlsIoPhase.Handshake),
            TlsAlert.UnknownCa.sentByPeer(TlsIoPhase.Handshake),
        )
    }

    /** A dial that a peer's alert refused for good is not dialed again; one that may pass is. This is the guard for every transport. */
    @Test
    fun aDialIsRepeatedOnlyWhenTheAlertMayPass() {
        val dialed = Dialed.Target(Dial("example.test", 443))
        for (number in refusedForGood.keys + mayPass.keys) {
            val failure = NotOpened(TlsAlert(number).sentByPeer(TlsIoPhase.Handshake), dialed)
            val expected = if (number in refusedForGood.keys) Repeat.Never else Repeat.Always
            assertEquals(expected, dialRepeat(failure), "alert $number")
        }
    }

    /**
     * Every byte in every phase, with everything an engine may know of the peer. A dial may fail at once by the alert, and is never the end
     * of a session. An open link ends for good only by an alert about our certificate from the server our check passed; its end names the
     * alert either way.
     */
    @Test
    fun everyAlertInEveryPhase() {
        val dialed = Dialed.Target(Dial("example.test", 443))
        for (number in 1..255) {
            val alert = TlsAlert(number)
            assertEquals(number, alert.number)
            for (phase in TlsIoPhase.entries) {
                val where = "alert $number, $phase"
                val inHandshake = phase == TlsIoPhase.Handshake
                val failsAgain = if (inHandshake) number in refusedForGoodNumbers else number in aboutOurCertificate
                val expected =
                    when {
                        inHandshake -> saidInAHandshake(number)
                        failsAgain -> FailureKind.loginNeeded
                        else -> FailureKind.noConnection
                    }
                for (peer in if (inHandshake) listOf(PeerProof.None) else everyProof) {
                    val fault = assertIs<TlsFault.RefusedByPeer>(alert.sentByPeer(phase, peer), where)
                    assertEquals(alert, fault.alert, where)
                    assertEquals(expected, fault.kind, "$where, $peer")
                    val end = assertIs<End.Lost>(linkEnd(TransportException(fault)), where)
                    assertEquals(alert, assertIs<HeardAlert.Told>(TlsLoss.alertOf(end.why)).alert, where)
                    val forGood = peer === PeerProof.Made && number in aboutOurCertificate
                    assertEquals(if (forGood) FailureKind.loginNeeded else FailureKind.noConnection, end.kind, "$where, $peer")
                    assertEquals(forGood, givesUp(end), "$where, $peer")
                }
                if (inHandshake) {
                    val fault = alert.sentByPeer(phase)
                    val dial = dialEnd(TransportException(fault), dialed)
                    assertEquals(if (failsAgain) Repeat.Never else Repeat.Always, dialRepeat(dial), where)
                    assertFalse(givesUp(dial), where)
                }
            }
        }
    }

    /** The table of [PeerProof]: by version and check at the handshake's end, and after the first data. */
    @Test
    fun theProofAtTheHandshakesEndAndAfterTheFirstData() {
        for (version in TlsVersion.entries) {
            for (check in listOf(CertificateCheck.Skipped, CertificateCheck.Required.Default.withHostnameCheck(HostnameCheck.Skipped))) {
                val skipped = PeerProof.atHandshakeEnd(version, check)
                assertEquals(PeerProof.None, skipped, "$version, $check")
                assertEquals(PeerProof.None, skipped.opened(), "$version, $check")
            }
            val checked = PeerProof.atHandshakeEnd(version, CertificateCheck.Required.Default)
            assertEquals(if (version == TlsVersion.Tls13) PeerProof.Made else PeerProof.WithFirstData, checked, "$version")
            assertEquals(PeerProof.Made, checked.opened(), "$version")
        }
    }

    private val everyProof = listOf(PeerProof.None, PeerProof.WithFirstData, PeerProof.Made)

    /** The server's word that it speaks none of our protocols fails the dial; the session dials on. */
    @Test
    fun noCommonProtocolIsNoVerdictForASession() {
        val refused = NoCommonProtocol(emptyList())
        assertEquals<FailureKind>(FailureKind.declined, refused.kind)
        assertEquals(Repeat.Never, dialRepeat(refused))
        assertFalse(givesUp(refused))
    }

    /** What a check of ours refused fails the dial at once; a session dials on, since another network may lead to the right server. */
    @Test
    fun aServerWeDoNotTrustEndsTheDialAndNotASession() {
        val dialed = Dialed.Target(Dial("example.test", 443))
        val refusals =
            listOf(
                TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.NoPeerCertificate),
                TransportFailure.Tls.ServerCertificateRejected(PeerCertificateRejection.RejectedByVerifier("self-signed")),
                TlsFault.CertificateInvalid(PlatformDetail.Text("expired")),
            ) + ChainFault.entries.map { TransportFailure.Tls.ServerCertificateRejected(notVerified(it)) }
        for (refusal in refusals) {
            val end = assertIs<Untrusted>(dialEnd(TransportException(refusal), dialed), "$refusal")
            assertEquals(Repeat.Never, dialRepeat(end), "$refusal")
            assertEquals<FailureKind>(FailureKind.notSecure, end.kind, "$refusal")
            assertFalse(givesUp(end), "$refusal")
        }
        assertEquals<FailureKind>(FailureKind.notSecure, Untrusted(TrustFailure.Alerted(TlsAlert.UnknownCa)).kind)
    }

    private fun notVerified(fault: ChainFault) =
        PeerCertificateRejection.ChainNotVerified(
            "example.test",
            ChainVerdict(fault, PlatformVerifyError.X509(1, "x")),
            TrustStoreUsed.NotReported,
            PresentedChain.NotReported,
        )

    /** Whatever the pins refuse, nobody proved who answers: the dial ends, and a session looks again, since another network may lead to the right server. */
    @Test
    fun aPinThatDoesNotMatchEndsTheDialAndNotASession() {
        val time = Instant.fromEpochSeconds(0)
        val dialed = Dialed.Target(Dial("example.test", 443))
        val refusals =
            listOf(
                CertificateHashPinningFailure.NoPeerCertificate,
                CertificateHashPinningFailure.HashMismatch(1, "sha-256:00"),
                CertificateHashPinningFailure.CertificateTooLarge(2.bytes, 1.bytes),
                CertificateHashPinningFailure.NotTemporallyValid(time, time, time),
                CertificateHashPinningFailure.ValidityPeriodTooLong(20.days, 14.days),
                CertificateHashPinningFailure.UnsupportedPublicKey("rsa"),
                CertificateHashPinningFailure.CertificateParseFailed("cut"),
            )
        for (failure in refusals) {
            val end = assertIs<Untrusted>(dialEnd(TransportException(TransportFailure.Tls.CertificateHashPinning(failure)), dialed))
            assertEquals(Repeat.Never, dialRepeat(end), "$failure")
            assertEquals<FailureKind>(FailureKind.notSecure, end.kind, "$failure")
            assertFalse(givesUp(end), "$failure")
        }
    }

    /** An alert the platform tells only as one of several is for good only when each of them would be; its end names none. */
    @Test
    fun anAlertToldAsOneOfSeveralNamesNone() {
        for ((alerts, forGood) in listOf(listOf(46, 116) to true, listOf(42) to true, listOf(46, 80) to false, emptyList<Int>() to false)) {
            for (peer in everyProof) {
                val fault = HeardAlert.OneOf(alerts.map { TlsAlert(it) }).fault(TlsIoPhase.Read, peer) { error("told") }
                val end = assertIs<End.Lost>(linkEnd(TransportException(fault)))
                assertEquals(HeardAlert.NotTold, TlsLoss.alertOf(end.why))
                assertEquals(forGood && peer === PeerProof.Made, givesUp(end), "$alerts, $peer")
            }
        }
    }

    /** Whether a session's default plan gives up on [why]. */
    private fun givesUp(why: Failure): Boolean = Reconnect.Exponential.decide(why, 1, Nanos(0)).fold({ true }, { false })

    /** A loss that no alert caused tells no alert. */
    @Test
    fun aLossOfAnotherKindTellsNoAlert() {
        assertEquals(HeardAlert.NotTold, TlsLoss.alertOf(LossKind.Other))
        assertEquals(HeardAlert.NotTold, TlsLoss.alertOf(LossKind.IdleTimeout))
    }

    /** What is not an alert of the peer stays the plain loss. */
    @Test
    fun aTlsFailureThatIsNoAlertIsTheOrdinaryLoss() {
        val end = assertIs<End.Lost>(linkEnd(TransportException(TlsFault.IoFailed(TlsIoPhase.Read, PlatformDetail.None))))
        assertEquals(LossKind.Other, end.why)
    }

    /** A setup step that failed for want of a thread is tried again (the threads come back); every other step fails the same way again. */
    @Test
    fun aSetupThatWaitedOnThreadsIsRetriedAndEveryOtherStepIsNot() {
        val dialed = Dialed.Target(Dial("example.test", 443))
        for (step in TlsSetupStep.entries) {
            val transient = step === TlsSetupStep.HandshakeThread
            val fault = TlsFault.SetupFailed(step)
            assertEquals<Retry>(if (transient) Retry.Soon else Retry.NotAsIs, fault.kind.retry, "$step")
            assertEquals(if (transient) Repeat.Always else Repeat.Never, dialRepeat(NotOpened(fault, dialed)), "$step")
        }
    }

    /** A loss prints the alert by the name this table has: `outcome` holds the names again, since a kind is a number and it depends on nothing. */
    @Test
    fun aLossByAnAlertPrintsTheAlertsName() {
        for (number in 0..255) {
            val alert = TlsAlert(number)
            val loss = TlsLoss.endedBy(RefusalEvidence.Unauthenticated(alert)).why.toString()
            val named = TlsAlerts.entries.find { it.number == number }
            assertEquals(if (named == null) "TLS alert $number, which no RFC lists" else "TLS alert ${named.label}", loss)
        }
        assertEquals("TlsLoss.Unnamed", TlsLoss.Unnamed.toString())
    }
}
