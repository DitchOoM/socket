package com.ditchoom.quic

import com.ditchoom.address.BindTo
import com.ditchoom.address.Dialed
import com.ditchoom.io.LocalStall
import com.ditchoom.io.datagram.DatagramRefusal
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.quic.session.QuicEarlyDataChange
import com.ditchoom.quic.session.QuicEarlyDataRejection
import com.ditchoom.transport.ClosedFault
import com.ditchoom.transport.DeviceNetwork
import com.ditchoom.transport.IoFault
import com.ditchoom.transport.NetworkAccess
import com.ditchoom.transport.NoCommonProtocol
import com.ditchoom.transport.NotBound
import com.ditchoom.transport.NotOpened
import com.ditchoom.transport.OwnCodeThrew
import com.ditchoom.transport.PeerProof
import com.ditchoom.transport.PlatformCode
import com.ditchoom.transport.PlatformDetail
import com.ditchoom.transport.SilentPhase
import com.ditchoom.transport.SocketOperation
import com.ditchoom.transport.TlsAlert
import com.ditchoom.transport.TlsIoPhase
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.TrustFailure
import com.ditchoom.transport.Untrusted
import com.ditchoom.transport.Waited
import com.ditchoom.transport.sentByPeer
import com.ditchoom.transport.sentHere
import com.ditchoom.transport.tls.ApplicationProtocol

/** No handshake was sent. [refusal] says which option or identity could not be used. */
@OptIn(ProtocolAuthor::class)
class QuicRejected internal constructor(
    val refusal: QuicRefusal,
) : Failure {
    override val kind: FailureKind
        get() =
            when (refusal) {
                is QuicRefusal.Option, is QuicRefusal.Platform, is QuicRefusal.Identity -> FailureKind.wrongCall
                is QuicRefusal.CaptureMemory ->
                    when (refusal.why) {
                        is QuicRefusal.CaptureMemory.Why.FactoryThrew -> FailureKind.unexpected
                        QuicRefusal.CaptureMemory.Why.NotNative -> FailureKind.wrongCall
                    }
                is QuicRefusal.InUse -> FailureKind.busy
            }

    override fun equals(other: Any?): Boolean = other is QuicRejected && refusal == other.refusal

    override fun hashCode(): Int = refusal.hashCode()

    override fun toString(): String = "Failure/Quic/Rejected($refusal)"
}

/**
 * The server rejected the client's 0-RTT for [reason] and changed what the early bytes relied on, as [change] says:
 * nothing written early reached the server, and the client ended the connection rather than replay it (RFC 9001 §4.6.2).
 * Connect again: the early block runs again on that connection.
 */
@OptIn(ProtocolAuthor::class)
class EarlyDataRefused internal constructor(
    val reason: QuicEarlyDataRejection,
    val change: QuicEarlyDataChange,
) : Failure {
    override val kind: FailureKind get() = FailureKind.noConnection

    override fun equals(other: Any?): Boolean = other is EarlyDataRefused && reason == other.reason && change == other.change

    override fun hashCode(): Int = 31 * reason.hashCode() + change.hashCode()

    override fun toString(): String = "Failure/Quic/EarlyDataRefused($reason, $change)"
}

/**
 * Why a connect that offered [offered] has no connection when its last handshake ended as this, in the cases of [NotOpened]: [Untrusted] (the
 * server's certificate, refused by a check or by our TLS library's alert), [NoCommonProtocol] (the server took none of [offered]), the early
 * data the server refused, a certificate of ours the server refused, and the reasons TCP gives for the same things. A loop or a call of ours
 * that threw is a defect, and its answer is [OwnCodeThrew]: a dial never raises.
 */
internal fun QuicConnectionEnd.dialFailure(
    offered: List<ApplicationProtocol>,
    dialed: Dialed,
    network: DeviceNetwork = DeviceNetwork.Unsaid,
): NotOpened =
    when (this) {
        is QuicConnectionEnd.Refused.Certificate.Theirs -> Untrusted(refusal)
        is QuicConnectionEnd.Refused.Certificate.Ours ->
            NotOpened.NotSecure.OwnCertificateRefused(dialed, alert.sentByPeer(TlsIoPhase.Handshake, PeerProof.Made))
        is QuicConnectionEnd.Refused.EarlyData -> NotOpened.TurnedAway.EarlyDataRefused(dialed, EarlyDataRefused(reason, change))
        is QuicConnectionEnd.Refused.BySystem.NoPermission ->
            NotOpened(
                TransportFailure.Connect.AccessDenied(dialed, denial.access),
                dialed,
            )
        is QuicConnectionEnd.Refused.BySystem.NothingSent -> NotOpened(asSaid(network, dialed, refusal.failure(dialed)), dialed)
        is QuicConnectionEnd.Closed.ByPeer.Protocol ->
            when {
                error is QuicError.CryptoError && error.tlsAlert == TLS_NO_APPLICATION_PROTOCOL -> NoCommonProtocol(offered)
                // The same words TCP's engines use for the same alert: what trying again promises is the alert's own.
                error is QuicError.CryptoError -> NotOpened(TlsAlert(error.tlsAlert).sentByPeer(TlsIoPhase.Handshake), dialed)
                else -> NotOpened(TransportFailure.Connect.HandshakeClosedByPeer(dialed, error.code, reason), dialed)
            }
        is QuicConnectionEnd.Closed.ByPeer.App ->
            NotOpened(TransportFailure.Connect.HandshakeClosedByPeerApplication(dialed, code.value, reason), dialed)
        is QuicConnectionEnd.Closed.ByUs.App ->
            when {
                error is QuicError.CryptoError && error.tlsAlert in CERTIFICATE_ALERTS ->
                    Untrusted(
                        TrustFailure.Alerted(TlsAlert(error.tlsAlert)),
                    )
                error is QuicError.CryptoError -> NotOpened(TlsAlert(error.tlsAlert).sentHere(), dialed)
                else ->
                    NotOpened(
                        TransportFailure.Connect.Unclassified(
                            dialed,
                            PlatformDetail.Text("this side closed the handshake with ${error.describe()}"),
                        ),
                        dialed,
                    )
            }
        // The idle timeout is the connection's own bound; the handshake's bound is the wait QUIC measured.
        is QuicConnectionEnd.TimedOut.Idle -> NotOpened(TransportFailure.Timeout.Handshake(localStall), dialed)
        is QuicConnectionEnd.TimedOut.Handshake ->
            NotOpened.NoAnswer.Silent(dialed, SilentPhase.Handshake, Waited.Of(progress.waited), LocalStall.Unsupported)
        is QuicConnectionEnd.TimedOut.NeverSent ->
            NotOpened(
                when (held) {
                    QuicPreSendHold.CheckingAddress -> TransportFailure.Timeout.CheckingAddress(waited, dialed, LocalStall.Unsupported)
                    else -> TransportFailure.Timeout.Connect(waited, dialed, LocalStall.Unsupported)
                },
                dialed,
            )
        is QuicConnectionEnd.Network.SocketFailed -> fault.notOpened(dialed)
        // A stateless reset (RFC 9000 §10.3): the peer forgot the handshake, as a TCP peer that resets one.
        is QuicConnectionEnd.Network.Unexplained -> NotOpened(TransportFailure.Connect.ResetWhileConnecting(dialed), dialed)
        QuicConnectionEnd.Network.Gone.NoNetwork ->
            NotOpened(asSaid(network, dialed, TransportFailure.Connect.NetworkUnreachable(dialed)), dialed)
        // This way to the server is gone, which is not that this device has no network.
        is QuicConnectionEnd.Network.Gone.AddressGone, QuicConnectionEnd.Network.Gone.NoPathLeft ->
            NotOpened(asSaid(network, dialed, TransportFailure.Connect.HostUnreachable(dialed)), dialed)
        is QuicConnectionEnd.Crashed -> OwnCodeThrew(cause)
        // Its owner stopped the loop.
        QuicConnectionEnd.Closed.ByUs.LoopStopped -> NotOpened(IoFault.ConnectCancelled, dialed)
        // A server-side lifecycle a client's connect never reaches.
        is QuicConnectionEnd.Closed.ByUs.ServerStopped, is QuicConnectionEnd.Closed.ByUs.Released ->
            NotOpened(TransportFailure.Connect.Unclassified(dialed, PlatformDetail.Text(toString())), dialed)
    }

/**
 * Whether a dial that ended so had no way to the peer. A system has the same word for a device without a network and for the one address that no
 * network of it leads to, so what an app is told of it is the device's own word.
 */
@InternalQuicApi
val QuicConnectionEnd.hadNoWay: Boolean
    get() =
        when (this) {
            is QuicConnectionEnd.Refused.BySystem.NothingSent ->
                refusal == QuicSendRefusal.NetworkUnreachable || refusal == QuicSendRefusal.HostUnreachable
            is QuicConnectionEnd.Network.Gone -> true
            else -> false
        }

/** [said], or the device's own word where the dial [hadNoWay] and the device has one. */
private fun QuicConnectionEnd.asSaid(
    network: DeviceNetwork,
    dialed: Dialed,
    said: TransportFailure,
): TransportFailure =
    if (!hadNoWay) {
        said
    } else {
        when (network) {
            DeviceNetwork.Some -> TransportFailure.Connect.HostUnreachable(dialed)
            DeviceNetwork.None -> TransportFailure.Connect.NetworkUnreachable(dialed)
            DeviceNetwork.Unsaid -> said
        }
    }

/** Why no listener was bound on [port] when its socket could not be opened as this fault says. */
internal fun QuicSocketFault.notBound(at: BindTo): NotBound =
    NotBound(
        at,
        failure(SocketOperation.Listen) { refusal, unnamed ->
            when (refusal) {
                DatagramRefusal.Address.InUse -> TransportFailure.Listen.AddressInUse(at.port)
                DatagramRefusal.Address.Unavailable -> TransportFailure.Listen.AddressNotLocal()
                DatagramRefusal.Address.NotPermitted -> TransportFailure.Listen.PermissionDenied(at.port)
                DatagramRefusal.LinkRefusal.Broken.OutOfMemory -> TransportFailure.Resource.OutOfMemory()
                else -> unnamed()
            }
        },
    )

/** Why no socket was opened to dial [dialed]. The local end is the system's pick, so one that is in use or gone is no mistake of the call. */
private fun QuicSocketFault.notOpened(dialed: Dialed): NotOpened =
    NotOpened(
        failure(SocketOperation.Connect) { refusal, unnamed ->
            when (refusal) {
                DatagramRefusal.Address.InUse, DatagramRefusal.Address.Unavailable -> TransportFailure.Connect.NoLocalPort(dialed)
                DatagramRefusal.Address.NotPermitted -> TransportFailure.Connect.AccessDenied(dialed, NetworkAccess.SystemPolicy)
                DatagramRefusal.LinkRefusal.Broken.OutOfMemory -> TransportFailure.Connect.OutOfMemory(dialed)
                else -> unnamed()
            }
        },
        dialed,
    )

/** This fault of a socket asked for at [site]; [named] says it where the engine names the refusal, else it is the exception's own. */
private fun QuicSocketFault.failure(
    site: SocketOperation,
    named: (DatagramRefusal, unnamed: () -> TransportFailure) -> TransportFailure,
): TransportFailure {
    fun of(thrown: Throwable): TransportFailure {
        val unnamed = {
            IoFault.Unmapped(site, PlatformCode.Jdk(thrown::class.simpleName ?: "Throwable"), PlatformDetail.Text(thrown.toString()))
        }
        return when (thrown) {
            is TransportException -> thrown.failure
            is SocketOpenRefused -> named(thrown.why, unnamed)
            else -> unnamed()
        }
    }
    return when (this) {
        is QuicSocketFault.DescriptorsExhausted -> TransportFailure.Resource.DescriptorsExhausted(exhaustion)
        QuicSocketFault.Closed -> ClosedFault.Closed
        is QuicSocketFault.Unnamed -> of(thrown)
        is QuicSocketFault.ReopenRefused -> of(thrown)
        is QuicSocketFault.MoveRefused -> of(thrown)
        is QuicSocketFault.OpenRefused -> of(thrown)
    }
}

private fun QuicSendRefusal.failure(dialed: Dialed): TransportFailure =
    when (this) {
        QuicSendRefusal.NetworkUnreachable -> TransportFailure.Connect.NetworkUnreachable(dialed)
        QuicSendRefusal.HostUnreachable -> TransportFailure.Connect.HostUnreachable(dialed)
        QuicSendRefusal.PortUnreachable -> TransportFailure.Connect.Refused(dialed)
        QuicSendRefusal.NoBufferSpace -> TransportFailure.Connect.OutOfMemory(dialed)
        // A firewall or a policy of this system, as the same errno at a TCP connect.
        QuicSendRefusal.PermissionDenied -> TransportFailure.Connect.AccessDenied(dialed, NetworkAccess.SystemPolicy)
        QuicSendRefusal.MessageTooLarge, is QuicSendRefusal.Unnamed ->
            TransportFailure.Connect.Unclassified(dialed, PlatformDetail.Text(toString()))
    }

/**
 * The TLS alerts (RFC 8446 §6.2) our TLS library closes with when it refuses the server's chain: `bad_certificate`,
 * `unsupported_certificate`, `certificate_revoked`, `certificate_expired`, `certificate_unknown`, `unknown_ca`.
 */
private val CERTIFICATE_ALERTS = setOf(42, 43, 44, 45, 46, 48)

/** TLS `no_application_protocol` (RFC 7301 §3.2, RFC 8446 §6.2). */
private const val TLS_NO_APPLICATION_PROTOCOL = 120
