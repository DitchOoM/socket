package com.ditchoom.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dialed
import com.ditchoom.io.LocalStall
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.Rejected
import com.ditchoom.outcome.Unavailable
import com.ditchoom.quic.session.QuicEarlyDataChange
import com.ditchoom.quic.session.QuicEarlyDataRejection
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Unreachable
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.sentByPeer
import com.ditchoom.transport.sentHere
import com.ditchoom.transport.tls.ApplicationProtocol

/** Nothing was opened: [refusal] says which option value cannot be honoured on this platform. */
class QuicRejected internal constructor(
    val refusal: QuicRefusal,
) : Rejected {
    override fun equals(other: Any?): Boolean = other is QuicRejected && refusal == other.refusal

    override fun hashCode(): Int = refusal.hashCode()

    override fun toString(): String = "Failure/Rejected/Quic/Rejected($refusal)"
}

/**
 * The server rejected the client's 0-RTT for [reason] and changed what the early bytes relied on, as [change] says:
 * nothing written early reached the server, and the client ended the connection rather than replay it (RFC 9001 §4.6.2).
 * Connect again: the early block runs again on that connection.
 */
class EarlyDataRefused internal constructor(
    val reason: QuicEarlyDataRejection,
    val change: QuicEarlyDataChange,
) : Unavailable {
    override fun equals(other: Any?): Boolean = other is EarlyDataRefused && reason == other.reason && change == other.change

    override fun hashCode(): Int = 31 * reason.hashCode() + change.hashCode()

    override fun toString(): String = "Failure/Unavailable/Quic/EarlyDataRefused($reason, $change)"
}

/**
 * Why a connect that offered [offered] has no connection when its last handshake ended as this: [Untrusted] (the
 * server's certificate, refused by a check or by our TLS library's alert), [NoCommonProtocol] (the server took none of [offered]), [EarlyDataRefused], or [Unreachable]
 * with the reason TCP gives for the same thing. A client certificate the server refused after our check passed is the end an open
 * connection has for it, so when the refusal came changes nothing. Our own failures (a loop or a call that threw) are defects and raise.
 */
internal fun QuicConnectionEnd.dialFailure(
    offered: List<ApplicationProtocol>,
    dialed: Dialed,
): Failure =
    when (this) {
        is QuicConnectionEnd.Refused.ServerCertificate -> Untrusted(refusal)
        is QuicConnectionEnd.Refused.ClientCertificate -> clientCertificateRefused()
        is QuicConnectionEnd.Refused.EarlyData -> EarlyDataRefused(reason, change)
        is QuicConnectionEnd.Refused.AccessDenied -> Unreachable(TransportFailure.Connect.AccessDenied(dialed, denial.access), dialed)
        is QuicConnectionEnd.Refused.HandshakeSend -> Unreachable(refusal.failure(dialed), dialed)
        is QuicConnectionEnd.ByASide.ByPeerTransport ->
            when {
                error is QuicError.CryptoError && error.tlsAlert == TLS_NO_APPLICATION_PROTOCOL -> NoCommonProtocol(offered)
                // The same words TCP's engines use for the same alert: what trying again promises is the alert's own.
                error is QuicError.CryptoError -> Unreachable(TlsAlert(error.tlsAlert).sentByPeer(TlsIoPhase.Handshake), dialed)
                else -> Unreachable(TransportFailure.Connect.HandshakeClosedByPeer(dialed, error.code, reason), dialed)
            }
        is QuicConnectionEnd.ByASide.ByPeerApplication ->
            Unreachable(TransportFailure.Connect.HandshakeClosedByPeerApplication(dialed, code.value, reason), dialed)
        is QuicConnectionEnd.ByASide.ByLocal ->
            when {
                error is QuicError.CryptoError && error.tlsAlert in CERTIFICATE_ALERTS ->
                    Untrusted(
                        TrustFailure.Alerted(TlsAlert(error.tlsAlert)),
                    )
                error is QuicError.CryptoError -> Unreachable(TlsAlert(error.tlsAlert).sentHere(), dialed)
                else ->
                    Unreachable(
                        TransportFailure.Connect.Unclassified(
                            dialed,
                            PlatformDetail.Text("this side closed the handshake with ${error.describe()}"),
                        ),
                        dialed,
                    )
            }
        is QuicConnectionEnd.TimedOut.Idle -> Unreachable(TransportFailure.Timeout.Handshake(localStall), dialed)
        is QuicConnectionEnd.TimedOut.Handshake -> Unreachable(TransportFailure.Timeout.Handshake(LocalStall.Unsupported), dialed)
        is QuicConnectionEnd.Lifecycle.NeverSent ->
            Unreachable(
                when (held) {
                    QuicPreSendHold.CheckingAddress -> TransportFailure.Timeout.CheckingAddress(waited, dialed, LocalStall.Unsupported)
                    else -> TransportFailure.Timeout.Connect(waited, dialed, LocalStall.Unsupported)
                },
                dialed,
            )
        is QuicConnectionEnd.Network.SocketFailed -> Unreachable(fault.failure(), dialed)
        // A stateless reset (RFC 9000 §10.3) or an active path that failed with no other to move to: the end records which, not the network's route.
        is QuicConnectionEnd.Network.NoErrorRecorded ->
            Unreachable(
                TransportFailure.Connect.Unclassified(dialed, PlatformDetail.Text("the connection ended with no error recorded")),
                dialed,
            )
        is QuicConnectionEnd.Network -> Unreachable(TransportFailure.Connect.NetworkUnreachable(dialed), dialed)
        is QuicConnectionEnd.OurFailure.Loop -> throw thrown
        is QuicConnectionEnd.OurFailure.Caller -> throw thrown
        is QuicConnectionEnd.OurFailure.Processing -> throw thrown
        // A loop stopped by its owner, or a server-side lifecycle a client's connect never reaches.
        is QuicConnectionEnd.OurFailure.LoopStopped, is QuicConnectionEnd.Lifecycle ->
            Unreachable(TransportFailure.Connect.Unclassified(dialed, PlatformDetail.Text(toString())), dialed)
    }

/** Why no listener was bound on [port] when its socket could not be opened as this fault says. */
internal fun QuicSocketFault.notBound(at: BindTo): NotBound = NotBound(at, failure())

private fun QuicSocketFault.failure(): TransportFailure =
    when (this) {
        is QuicSocketFault.DescriptorsExhausted -> TransportFailure.Resource.DescriptorsExhausted(exhaustion)
        QuicSocketFault.Closed -> ClosedFault.Closed
        is QuicSocketFault.Unnamed -> thrown.failure()
        is QuicSocketFault.ReopenRefused -> thrown.failure()
        is QuicSocketFault.MoveRefused -> thrown.failure()
        is QuicSocketFault.OpenRefused -> thrown.failure()
    }

private fun Throwable.failure(): TransportFailure =
    (this as? TransportException)?.failure
        ?: IoFault.Unmapped(
            SocketOperation.Connect,
            PlatformCode.Jdk(this::class.simpleName ?: "Throwable"),
            PlatformDetail.Text(toString()),
        )

private fun QuicSendRefusal.failure(dialed: Dialed): TransportFailure =
    when (this) {
        QuicSendRefusal.NetworkUnreachable -> TransportFailure.Connect.NetworkUnreachable(dialed)
        QuicSendRefusal.HostUnreachable -> TransportFailure.Connect.HostUnreachable(dialed)
        QuicSendRefusal.PortUnreachable -> TransportFailure.Connect.Refused(dialed)
        QuicSendRefusal.NoBufferSpace -> TransportFailure.Connect.OutOfMemory(dialed)
        QuicSendRefusal.MessageTooLarge, QuicSendRefusal.PermissionDenied, is QuicSendRefusal.Unnamed ->
            TransportFailure.Connect.Unclassified(dialed, PlatformDetail.Text(toString()))
    }

/**
 * The TLS alerts (RFC 8446 §6.2) our TLS library closes with when it refuses the server's chain: `bad_certificate`,
 * `unsupported_certificate`, `certificate_revoked`, `certificate_expired`, `certificate_unknown`, `unknown_ca`.
 */
private val CERTIFICATE_ALERTS = setOf(42, 43, 44, 45, 46, 48)

/** TLS `no_application_protocol` (RFC 7301 §3.2, RFC 8446 §6.2). */
private const val TLS_NO_APPLICATION_PROTOCOL = 120
