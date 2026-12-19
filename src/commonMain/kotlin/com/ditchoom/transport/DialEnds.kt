@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dialed
import com.ditchoom.io.LinkFailures
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.ExperimentalSansIoApi

/**
 * Why a dial that threw [e] made no link. Only a socket's own failure (a [ConnectionFailure], or any other I/O failure,
 * [PlatformIOException]) is the network's; anything else thrown is a bug here: `End.Threw` holding it.
 */
@InternalSocketApi
fun dialEnd(
    e: Throwable,
    dialed: Dialed,
): Failure =
    when {
        // A certificate that is not trusted is its own leaf: the one dial failure that is never worth another try.
        e is ServerCertificateRejectedException -> Untrusted(TrustFailure.Chain(e.rejection))
        e is CertificateHashPinningException -> Untrusted(TrustFailure.Pin(e.failure))
        e is SSLSocketException && e.reason == ConnectionFailureReason.TlsBadCertificate ->
            Untrusted(TrustFailure.Chain(PeerCertificateRejection.RejectedByVerifier(e.message.orEmpty())))
        e is SocketConnectionException -> Unreachable(e.reason, e.dialed)
        e is ConnectionFailure -> Unreachable(e.reason, dialed)
        e is PlatformIOException -> Unreachable(ConnectionFailureReason.Unknown(e.toString()), dialed)
        else -> End.Threw(e)
    }

/**
 * Why a server took no connection from a peer because [e] was thrown while it was prepared: as [dialEnd] says for a dial, with
 * no target, since nothing was dialed.
 */
@InternalSocketApi
fun acceptEnd(e: Throwable): Failure =
    when {
        e is ServerCertificateRejectedException -> Untrusted(TrustFailure.Chain(e.rejection))
        e is CertificateHashPinningException -> Untrusted(TrustFailure.Pin(e.failure))
        e is SSLSocketException && e.reason == ConnectionFailureReason.TlsBadCertificate ->
            Untrusted(TrustFailure.Chain(PeerCertificateRejection.RejectedByVerifier(e.message.orEmpty())))
        e is ConnectionFailure -> NotAccepted(e.reason)
        e is PlatformIOException -> NotAccepted(ConnectionFailureReason.Unknown(e.toString()))
        else -> End.Threw(e)
    }

/**
 * How a link that threw [e] while open ended. Only an I/O failure ([PlatformIOException]) is the link's; anything else
 * thrown is a bug here: `End.Threw` holding it.
 */
@InternalSocketApi
fun linkEnd(e: Throwable): End =
    when (e) {
        is SocketClosedException.ConnectionReset, is SocketClosedException.BrokenPipe -> LinkFailures.peerReset
        is SocketClosedException.EndUnconfirmed -> End.Lost(LossKind.EndUnconfirmed)
        is PlatformIOException -> End.Lost(LossKind.Other)
        else -> End.Threw(e)
    }
