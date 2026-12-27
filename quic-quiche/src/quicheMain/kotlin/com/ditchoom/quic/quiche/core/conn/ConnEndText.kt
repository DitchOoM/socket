package com.ditchoom.quic.quiche.core.conn

import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.describe
import com.ditchoom.quic.quiche.core.life.ConnEnd
import com.ditchoom.quic.quiche.core.observe.LoopEnd

/**
 * This end as the public end's `describe()` renders it, group first: a close in full (`peer: transport ProtocolViolation
 * (0xa), frame CRYPTO (0x6), reason "…"`), anything else by its kind and what it carries. Off the hot path: written
 * only into evidence and live reads.
 */
internal fun ConnEnd.describe(): String =
    when (val end = this) {
        is ConnEnd.ByPeerTransport ->
            QuicConnectionEnd.Closed.ByPeer
                .Protocol(end.error, end.frame, end.reason)
                .describe()
        is ConnEnd.ByPeerApplication ->
            QuicConnectionEnd.Closed.ByPeer
                .App(end.code, end.reason)
                .describe()
        is ConnEnd.ByLocal ->
            QuicConnectionEnd.Closed.ByUs
                .App(end.error)
                .describe()
        is ConnEnd.IdleTimeout -> "timed out: Idle(${end.localStall})"
        is ConnEnd.HandshakeTimedOut -> "timed out: Handshake(waited ${end.progress.waited}, ${end.progress.probes} probes)"
        is ConnEnd.HandshakeSendRefused -> "refused: NothingSent(${end.refusal::class.simpleName})"
        is ConnEnd.NeverSent -> "timed out: NeverSent(waited ${end.waited}, held by ${end.held})"
        is ConnEnd.AccessDenied -> "refused: NoPermission(${end.denial})"
        is ConnEnd.ServerCertificateRefused -> "refused: Theirs(${end.refusal})"
        is ConnEnd.EarlyDataRejected -> "refused: EarlyData(${end.reason}, ${end.change})"
        is ConnEnd.SocketFailed -> "network: SocketFailed(${end.fault::class.simpleName})"
        is ConnEnd.ProcessingFailed -> "crashed: ${end.thrown.throwable}, in Processing"
        is ConnEnd.CallerFailed -> "crashed: ${end.thrown.throwable}, in Caller"
        is ConnEnd.LoopFailed ->
            when (val loop = end.loop) {
                is LoopEnd.PassFailed -> "crashed: ${loop.failure}, in Loop"
                is LoopEnd.ThreadRefused -> "network: SocketFailed(its loop's thread was refused: ${loop.failure})"
            }
        is ConnEnd.LoopStopped -> "closed: LoopStopped"
        is ConnEnd.ServerClosed -> "closed: ServerStopped(notice=Sent)"
        is ConnEnd.ServerClosedUnsettled -> "closed: ServerStopped(notice=NotSent)"
        is ConnEnd.NoErrorRecorded -> "network: Unexplained"
        is ConnEnd.Released -> "closed: Released"
        is ConnEnd.NetworkLost -> "network: NoNetwork"
        is ConnEnd.LocalAddressGone -> "network: AddressGone(ended=IdleTime)"
        is ConnEnd.NoWayBack -> "network: AddressGone(ended=NoWayBack)"
        is ConnEnd.NoUsablePath -> "network: NoPathLeft"
    }
