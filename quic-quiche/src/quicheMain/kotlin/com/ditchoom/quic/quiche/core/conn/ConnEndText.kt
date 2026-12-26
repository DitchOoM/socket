package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.describe
import com.ditchoom.quic.quiche.core.life.ConnEnd

/**
 * This end as the public end's `describe()` renders it, group first: a close in full (`peer: transport ProtocolViolation
 * (0xa), frame CRYPTO (0x6), reason "…"`), anything else by its kind and what it carries. Off the hot path: written
 * only into evidence and live reads.
 */
internal fun ConnEnd.describe(): String =
    when (val end = this) {
        is ConnEnd.ByPeerTransport -> QuicConnectionEnd.ByASide.ByPeerTransport(end.error, end.frame, end.reason).describe()
        is ConnEnd.ByPeerApplication -> QuicConnectionEnd.ByASide.ByPeerApplication(end.code, end.reason).describe()
        is ConnEnd.ByLocal -> QuicConnectionEnd.ByASide.ByLocal(end.error).describe()
        is ConnEnd.IdleTimeout -> "timed out: Idle(${end.localStall})"
        is ConnEnd.HandshakeTimedOut -> "timed out: Handshake(waited ${end.progress.waited}, ${end.progress.probes} probes)"
        is ConnEnd.HandshakeSendRefused -> "refused: HandshakeSend(${end.refusal::class.simpleName})"
        is ConnEnd.NeverSent -> "lifecycle: NeverSent(waited ${end.waited}, held by ${end.held})"
        is ConnEnd.AccessDenied -> "refused: AccessDenied(${end.denial})"
        is ConnEnd.ServerCertificateRefused -> "refused: ServerCertificate(${end.refusal})"
        is ConnEnd.EarlyDataRejected -> "refused: EarlyData(${end.reason}, ${end.change})"
        is ConnEnd.SocketFailed -> "network: SocketFailed(${end.fault::class.simpleName})"
        is ConnEnd.ProcessingFailed -> "our failure: Processing(${end.thrown.throwable})"
        is ConnEnd.CallerFailed -> "our failure: Caller(${end.thrown.throwable})"
        is ConnEnd.LoopFailed -> "our failure: Loop"
        is ConnEnd.LoopStopped -> "our failure: LoopStopped"
        is ConnEnd.ServerClosed -> "lifecycle: ServerClosed"
        is ConnEnd.ServerClosedUnsettled -> "lifecycle: ServerClosedUnsettled"
        is ConnEnd.NoErrorRecorded -> "network: NoErrorRecorded"
        is ConnEnd.Released -> "lifecycle: Released"
        is ConnEnd.NetworkLost -> "network: Lost"
        is ConnEnd.LocalAddressGone -> "network: LocalAddressGone"
        is ConnEnd.NoWayBack -> "network: NoWayBack"
        is ConnEnd.NoUsablePath -> "network: NoUsablePath"
    }
