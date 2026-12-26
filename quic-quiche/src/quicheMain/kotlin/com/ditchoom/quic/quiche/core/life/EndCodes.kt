package com.ditchoom.quic.quiche.core.life

import com.ditchoom.quic.QuicError
import com.ditchoom.quic.tlsAlert

/** Whether an end is one a recording should be kept for. */
internal enum class EndKind { Normal, Abnormal }

/** The code a flight record stores for this end. */
internal fun ConnEnd.flightCode(): Int =
    when (this) {
        is ConnEnd.ByPeerTransport, is ConnEnd.ByPeerApplication -> 1
        is ConnEnd.ByLocal -> 2
        is ConnEnd.IdleTimeout -> 3
        is ConnEnd.HandshakeTimedOut -> 4
        is ConnEnd.SocketFailed -> 5
        is ConnEnd.ProcessingFailed -> 6
        is ConnEnd.CallerFailed -> 7
        is ConnEnd.LoopFailed -> 8
        is ConnEnd.LoopStopped -> 9
        is ConnEnd.ServerClosed -> 10
        is ConnEnd.NoErrorRecorded -> 11
        is ConnEnd.Released -> 12
        is ConnEnd.NetworkLost -> 13
        is ConnEnd.LocalAddressGone -> 14
        is ConnEnd.ServerClosedUnsettled -> 15
        is ConnEnd.NoUsablePath -> 16
        is ConnEnd.HandshakeSendRefused -> 17
        is ConnEnd.AccessDenied -> 18
        is ConnEnd.EarlyDataRejected -> 19
        is ConnEnd.ServerCertificateRefused -> 20
        is ConnEnd.NeverSent -> 21
        is ConnEnd.NoWayBack -> 22
    }

/** The wire error this end carries, as a number, for the flight record; zero when it carries none. */
internal fun ConnEnd.errorCode(): Long =
    when (this) {
        is ConnEnd.ByPeerTransport -> error.code
        is ConnEnd.ByPeerApplication -> code.value
        is ConnEnd.ByLocal -> error.code
        is ConnEnd.ServerCertificateRefused -> QuicError.CryptoError(refusal.tlsAlert).code
        is ConnEnd.IdleTimeout, is ConnEnd.HandshakeTimedOut, is ConnEnd.HandshakeSendRefused, is ConnEnd.AccessDenied,
        is ConnEnd.NeverSent, is ConnEnd.SocketFailed, is ConnEnd.ProcessingFailed,
        is ConnEnd.CallerFailed, is ConnEnd.LoopFailed, is ConnEnd.LoopStopped, is ConnEnd.ServerClosed,
        is ConnEnd.NoErrorRecorded, is ConnEnd.Released, is ConnEnd.NetworkLost, is ConnEnd.LocalAddressGone,
        is ConnEnd.NoWayBack, is ConnEnd.ServerClosedUnsettled, is ConnEnd.NoUsablePath, is ConnEnd.EarlyDataRejected,
        -> 0L
    }

/** A close both sides agreed on with no error is normal; every other end is kept. */
internal fun ConnEnd.kind(): EndKind =
    when (this) {
        is ConnEnd.ByPeerTransport -> if (error is QuicError.NoError) EndKind.Normal else EndKind.Abnormal
        is ConnEnd.ByPeerApplication -> EndKind.Abnormal
        is ConnEnd.ByLocal -> if (error is QuicError.NoError) EndKind.Normal else EndKind.Abnormal
        is ConnEnd.IdleTimeout, is ConnEnd.HandshakeTimedOut, is ConnEnd.HandshakeSendRefused, is ConnEnd.AccessDenied,
        is ConnEnd.NeverSent, is ConnEnd.SocketFailed, is ConnEnd.ProcessingFailed,
        is ConnEnd.CallerFailed, is ConnEnd.LoopFailed, is ConnEnd.NoErrorRecorded, is ConnEnd.NetworkLost,
        is ConnEnd.LocalAddressGone, is ConnEnd.NoWayBack, is ConnEnd.ServerClosedUnsettled, is ConnEnd.NoUsablePath,
        is ConnEnd.EarlyDataRejected, is ConnEnd.ServerCertificateRefused,
        -> EndKind.Abnormal
        is ConnEnd.LoopStopped, is ConnEnd.ServerClosed, is ConnEnd.Released -> EndKind.Normal
    }
