package com.ditchoom.transport

import com.ditchoom.outcome.End
import com.ditchoom.outcome.FailureFacts.Retry
import com.ditchoom.outcome.InternalOutcomeApi
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import kotlin.jvm.JvmInline

/**
 * A TLS alert (RFC 8446 section 6): the one byte a TLS peer ends or refuses a connection with. Every engine on every platform names
 * an alert by this number, so TCP and QUIC say the same of the same alert. A number no RFC lists is kept as a number: [label]
 * names it so. What an alert promises about trying again depends on when it came ([retryAfter]).
 */
@JvmInline
value class TlsAlert private constructor(
    /** The alert's byte, 0 to 255. */
    val number: Int,
) {
    /** The name the RFCs give the alert, or `alert <number>` when none lists it. */
    val label: String get() = TlsAlerts.labelOf(number)

    /**
     * What the same call promises after this alert came in [phase]: from the one table, never from the exception class an engine used.
     * In the handshake an alert is about what this side offered; on an open connection only one about our certificate says that the next
     * connection ends the same way, since everything else was agreed.
     */
    fun retryAfter(phase: TlsIoPhase): Retry =
        when (TlsAlerts.saysOf(number)) {
            AlertSays.RefusesOurCertificate -> Retry.NotAsIs
            AlertSays.TheSameCallFailsAgain ->
                when (phase) {
                    TlsIoPhase.Handshake -> Retry.NotAsIs
                    TlsIoPhase.Read, TlsIoPhase.Write, TlsIoPhase.Shutdown, TlsIoPhase.Wrap, TlsIoPhase.Unwrap -> Retry.Transient
                }
            AlertSays.Gone, AlertSays.AnotherTryMayWork, AlertSays.Unlisted -> Retry.Transient
        }

    override fun toString(): String = "$label ($number)"

    companion object {
        private const val BYTE = 0xff

        /** The alert whose byte is [number]: an alert is one byte, so only its low eight bits count (a signed byte, as the JDK prints it, is the same alert). */
        operator fun invoke(number: Int): TlsAlert = TlsAlert(number and BYTE)

        val CloseNotify: TlsAlert = TlsAlert(0)
        val HandshakeFailure: TlsAlert = TlsAlert(40)
        val BadCertificate: TlsAlert = TlsAlert(42)
        val CertificateExpired: TlsAlert = TlsAlert(45)
        val UnknownCa: TlsAlert = TlsAlert(48)
        val ProtocolVersion: TlsAlert = TlsAlert(70)
        val InternalError: TlsAlert = TlsAlert(80)
        val CertificateRequired: TlsAlert = TlsAlert(116)
        val NoApplicationProtocol: TlsAlert = TlsAlert(120)
    }
}

/** What a fatal alert promises about the same call made again. */
internal enum class AlertSays {
    /** The peer went away in good order, before we were done. */
    Gone,

    /** Something went wrong this time: another try may work. */
    AnotherTryMayWork,

    /** The peer refuses what this side offers, or cannot make sense of it: the same call ends the same way. */
    TheSameCallFailsAgain,

    /** The peer refuses this side's certificate, or that it has none: every connection with it ends the same way, an open one too. */
    RefusesOurCertificate,

    /** No RFC lists the number: nothing is promised, and nothing is claimed about the same call. */
    Unlisted,
}

/**
 * What a refusal is known from, and so what it may end: evidence [ForGood] a session, any other the one dial or call. So a lost link is for good only by an [AuthenticatedPeer]. `Untrusted` takes a [TrustFailure], which is an [OurVerdict]: that ends the dial, and a session only when no other server could have made it ([redial]).
 */
@InternalSocketApi
sealed interface RefusalEvidence {
    /** May end a session for good. */
    sealed interface ForGood : RefusalEvidence

    /** A check of ours ran in this handshake on what the server presented, and refused it. */
    sealed interface OurVerdict : RefusalEvidence

    /** [alert] is the word of the server our check passed ([PeerProof.Made]). */
    class AuthenticatedPeer internal constructor(
        val alert: TlsAlert,
    ) : ForGood

    /** [alert] came without [PeerProof.Made]. */
    class Unauthenticated internal constructor(
        val alert: TlsAlert,
    ) : RefusalEvidence
}

/** What this alert is evidence of on a link whose engine knows [peer] of who sent it. */
@InternalSocketApi
fun TlsAlert.evidenceFrom(peer: PeerProof): RefusalEvidence =
    when (peer) {
        PeerProof.Made -> RefusalEvidence.AuthenticatedPeer(this)
        PeerProof.None, PeerProof.WithFirstData -> RefusalEvidence.Unauthenticated(this)
    }

/**
 * What a session's next dial promises after this evidence: [Retry.NotAsIs] ends it. The one place that says which servers we did not
 * trust may be somebody else in the server's place ([Retry.OnNetworkChange]): every one, but for a pinned certificate that is the
 * pinned one and cannot be used.
 */
internal val RefusalEvidence.redial: Retry
    get() =
        when (this) {
            is TrustFailure.Chain, is TrustFailure.Alerted -> Retry.OnNetworkChange
            is TrustFailure.Pin ->
                when (failure) {
                    is CertificateHashPinningFailure.NoPeerCertificate,
                    is CertificateHashPinningFailure.HashMismatch,
                    is CertificateHashPinningFailure.CertificateTooLarge,
                    is CertificateHashPinningFailure.NotTemporallyValid,
                    -> Retry.OnNetworkChange
                    // The hash matched: it is the pinned certificate, and the pin is of one that pinning does not allow.
                    is CertificateHashPinningFailure.ValidityPeriodTooLong,
                    is CertificateHashPinningFailure.UnsupportedPublicKey,
                    is CertificateHashPinningFailure.CertificateParseFailed,
                    -> Retry.NotAsIs
                }
            is RefusalEvidence.AuthenticatedPeer ->
                if (TlsAlerts.saysOf(alert.number) == AlertSays.RefusesOurCertificate) Retry.NotAsIs else Retry.Transient
            is RefusalEvidence.Unauthenticated -> Retry.Transient
        }

/**
 * The alerts a TLS peer can end a connection with, by number (RFC 8446 section 6, and the older ones of RFC 5246 and RFC 6066), and
 * what each says about trying again: the one table for every engine and transport.
 */
internal enum class TlsAlerts(
    val number: Int,
    /** The name the RFCs give it, which the JDK's messages carry. */
    val label: String,
    val says: AlertSays,
) {
    CloseNotify(0, "close_notify", AlertSays.Gone),
    UnexpectedMessage(10, "unexpected_message", AlertSays.TheSameCallFailsAgain),

    /** "Never observed between proper implementations, except when messages were corrupted in the network" (RFC 8446 section 6.2). */
    BadRecordMac(20, "bad_record_mac", AlertSays.AnotherTryMayWork),
    DecryptionFailed(21, "decryption_failed", AlertSays.AnotherTryMayWork),
    RecordOverflow(22, "record_overflow", AlertSays.TheSameCallFailsAgain),
    DecompressionFailure(30, "decompression_failure", AlertSays.TheSameCallFailsAgain),
    HandshakeFailure(40, "handshake_failure", AlertSays.TheSameCallFailsAgain),
    NoCertificate(41, "no_certificate", AlertSays.TheSameCallFailsAgain),
    BadCertificate(42, "bad_certificate", AlertSays.RefusesOurCertificate),
    UnsupportedCertificate(43, "unsupported_certificate", AlertSays.RefusesOurCertificate),
    CertificateRevoked(44, "certificate_revoked", AlertSays.RefusesOurCertificate),
    CertificateExpired(45, "certificate_expired", AlertSays.RefusesOurCertificate),
    CertificateUnknown(46, "certificate_unknown", AlertSays.RefusesOurCertificate),
    IllegalParameter(47, "illegal_parameter", AlertSays.TheSameCallFailsAgain),
    UnknownCa(48, "unknown_ca", AlertSays.RefusesOurCertificate),
    AccessDenied(49, "access_denied", AlertSays.RefusesOurCertificate),
    DecodeError(50, "decode_error", AlertSays.TheSameCallFailsAgain),
    DecryptError(51, "decrypt_error", AlertSays.TheSameCallFailsAgain),
    ExportRestriction(60, "export_restriction", AlertSays.TheSameCallFailsAgain),
    ProtocolVersion(70, "protocol_version", AlertSays.TheSameCallFailsAgain),
    InsufficientSecurity(71, "insufficient_security", AlertSays.TheSameCallFailsAgain),
    InternalError(80, "internal_error", AlertSays.AnotherTryMayWork),
    InappropriateFallback(86, "inappropriate_fallback", AlertSays.TheSameCallFailsAgain),
    UserCanceled(90, "user_canceled", AlertSays.AnotherTryMayWork),
    NoRenegotiation(100, "no_renegotiation", AlertSays.TheSameCallFailsAgain),
    MissingExtension(109, "missing_extension", AlertSays.TheSameCallFailsAgain),
    UnsupportedExtension(110, "unsupported_extension", AlertSays.TheSameCallFailsAgain),
    CertificateUnobtainable(111, "certificate_unobtainable", AlertSays.TheSameCallFailsAgain),
    UnrecognizedName(112, "unrecognized_name", AlertSays.TheSameCallFailsAgain),
    BadCertificateStatusResponse(113, "bad_certificate_status_response", AlertSays.TheSameCallFailsAgain),
    BadCertificateHashValue(114, "bad_certificate_hash_value", AlertSays.TheSameCallFailsAgain),

    /** The ticket we offered is no longer known: the session is dropped, and the next handshake is a whole one. */
    UnknownPskIdentity(115, "unknown_psk_identity", AlertSays.AnotherTryMayWork),
    CertificateRequired(116, "certificate_required", AlertSays.RefusesOurCertificate),
    NoApplicationProtocol(120, "no_application_protocol", AlertSays.TheSameCallFailsAgain),

    /** The server wants the client hello again with Encrypted Client Hello configs it sends along (RFC 9849). */
    EchRequired(121, "ech_required", AlertSays.AnotherTryMayWork),
    ;

    companion object {
        /** The name of the alert [number], or `alert <number>` when no RFC lists it. */
        fun labelOf(number: Int): String = entries.firstOrNull { it.number == number }?.label ?: "alert $number"

        /** What the alert [number] says about the same call made again. */
        fun saysOf(number: Int): AlertSays = entries.firstOrNull { it.number == number }?.says ?: AlertSays.Unlisted

        /** The number of the alert the RFC name [label] names, or [HeardAlert.NotTold]. */
        fun heardNamed(label: String): HeardAlert =
            entries.firstOrNull { it.label == label }?.let { HeardAlert.Told(TlsAlert(it.number)) } ?: HeardAlert.NotTold
    }
}

/** What an engine's words, or code, say of an alert the peer sent: its number, or that the platform tells none. */
@InternalSocketApi
sealed interface HeardAlert {
    /** The platform names the alert, by name or by number. */
    class Told(
        val alert: TlsAlert,
    ) : HeardAlert

    /** The platform gives one status to several alerts, [alerts]: which of them came is not told. */
    class OneOf(
        val alerts: List<TlsAlert>,
    ) : HeardAlert

    /** The words name none: a failure of our own side's checks, or words we cannot read. Never a guess. */
    data object NotTold : HeardAlert

    companion object {
        /** The alert [number] names, or [NotTold] when it is no byte. */
        fun numbered(number: Int): HeardAlert = if (number in 0..255) Told(TlsAlert(number)) else NotTold

        /** The alert the RFC name [label] names, or [NotTold]. */
        fun named(label: String): HeardAlert = TlsAlerts.heardNamed(label)
    }
}

/** The failure an alert of the peer in [phase] comes to, with what the engine knows of the [peer], or [otherwise] when the platform told none. */
@InternalSocketApi
fun HeardAlert.fault(
    phase: TlsIoPhase,
    peer: PeerProof = PeerProof.None,
    otherwise: () -> TlsFault,
): TlsFault =
    when (this) {
        is HeardAlert.Told -> alert.sentByPeer(phase, peer)
        is HeardAlert.OneOf -> TlsFault.RefusedByPeerAs(alerts, phase, peer)
        HeardAlert.NotTold -> otherwise()
    }

/**
 * What the peer ending a connection with [this] alert during [phase] comes to, with what the engine knows of the [peer]. A close_notify is
 * the peer going away, not a refusal.
 */
@InternalSocketApi
fun TlsAlert.sentByPeer(
    phase: TlsIoPhase,
    peer: PeerProof = PeerProof.None,
): TlsFault =
    if (TlsAlerts.saysOf(number) == AlertSays.Gone) {
        when (phase) {
            TlsIoPhase.Handshake -> TlsFault.HandshakeFailed(peerClosed)
            else -> TlsFault.IoFailed(phase, peerClosed)
        }
    } else {
        TlsFault.RefusedByPeer(this, phase, peer)
    }

/**
 * What this side ending the handshake with [this] alert comes to, when the platform does not report why. An alert that says the
 * same call fails again is the TLS stack's ([TlsFault.Platform]); one that may pass is a failed handshake.
 */
@InternalSocketApi
fun TlsAlert.sentHere(): TlsFault {
    val text = PlatformDetail.Text("this side closed the handshake with TLS alert $number ($label)")
    return when (TlsAlerts.saysOf(number)) {
        AlertSays.TheSameCallFailsAgain, AlertSays.RefusesOurCertificate -> TlsFault.Platform(text)
        AlertSays.Gone, AlertSays.AnotherTryMayWork, AlertSays.Unlisted -> TlsFault.HandshakeFailed(text)
    }
}

/** The peer's end in the middle of a handshake or a record, by a close_notify or by an engine that says its direction is over. */
@InternalSocketApi
val peerClosed: PlatformDetail = PlatformDetail.Text("The peer closed the TLS connection before it was done")

/**
 * How a link ends that a TLS alert of the peer ended while it was open: `End.Lost` whose kind, with this module's prefix (`0x0010`),
 * names the alert, and whose `retry` is what the evidence promises. TLS 1.3 sends a refused client certificate only after the dial returned, so
 * this is how that refusal reaches a caller who reads.
 */
@InternalSocketApi
object TlsLoss {
    private const val PREFIX = 0x0010_0000
    private const val UNNAMED = PREFIX or 0x100
    private const val ALERT = 0xFF

    /** The kind of a loss the platform told only as one of several alerts. */
    val Unnamed: LossKind = LossKind(UNNAMED)

    /** The end of a link that [evidence] ended. */
    fun endedBy(evidence: RefusalEvidence): End.Lost =
        when (evidence) {
            is RefusalEvidence.AuthenticatedPeer -> lost(LossKind(PREFIX or evidence.alert.number), evidence)
            is RefusalEvidence.Unauthenticated -> End.Lost(LossKind(PREFIX or evidence.alert.number))
            is TrustFailure -> End.Lost(LossKind.Other, LossCause.Failed(Untrusted(evidence)))
        }

    /** The end of a link that one of [alerts] of the [peer] ended: for good only if each of them would be. */
    internal fun endedByOneOf(
        alerts: List<TlsAlert>,
        peer: PeerProof,
    ): End.Lost {
        val forGood =
            alerts
                .map {
                    it.evidenceFrom(
                        peer,
                    )
                }.filterIsInstance<RefusalEvidence.ForGood>()
                .filter { it.redial === Retry.NotAsIs }
        return if (forGood.isEmpty() || forGood.size < alerts.size) End.Lost(Unnamed) else lost(Unnamed, forGood.first())
    }

    @OptIn(InternalOutcomeApi::class)
    private fun lost(
        why: LossKind,
        evidence: RefusalEvidence.ForGood,
    ): End.Lost = if (evidence.redial === Retry.NotAsIs) End.Lost.refusedForGood(why) else End.Lost(why)

    /** The alert behind [kind], or [HeardAlert.NotTold] when the loss is not a TLS one, or the platform did not name it. */
    fun alertOf(kind: LossKind): HeardAlert =
        if ((kind.id and ALERT.inv()) == PREFIX) HeardAlert.numbered(kind.id and ALERT) else HeardAlert.NotTold
}
