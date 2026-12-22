@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dialed
import com.ditchoom.io.LinkFailures
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.ExperimentalSansIoApi

/**
 * Why a dial that threw [e] made no link. Only a socket's own failure (a [TransportException]) is the network's; anything else
 * thrown is a bug here: `End.Threw` holding it.
 */
@InternalSocketApi
fun dialEnd(
    e: Throwable,
    dialed: Dialed,
): Failure =
    if (e !is TransportException) {
        End.Threw(e)
    } else {
        when (val failure = e.failure) {
            // A certificate that is not trusted is its own leaf: the one dial failure that is never worth another try.
            is TransportFailure.Tls.ServerCertificateRejected -> Untrusted(TrustFailure.Chain(failure.rejection))
            is TransportFailure.Tls.CertificateHashPinning -> Untrusted(TrustFailure.Pin(failure.failure))
            is TransportFailure.Tls.ClientCertificateRejected, is TlsFault.CertificateInvalid ->
                Untrusted(TrustFailure.Chain(PeerCertificateRejection.RejectedByVerifier(e.message.orEmpty())))
            is TransportFailure.Connect -> Unreachable(failure, failure.dialed)
            else -> Unreachable(failure, dialed)
        }
    }

/**
 * Why a server took no connection from a peer because [e] was thrown while it was prepared: as [dialEnd] says for a dial, with
 * no target, since nothing was dialed.
 */
@InternalSocketApi
fun acceptEnd(e: Throwable): Failure =
    if (e !is TransportException) {
        End.Threw(e)
    } else {
        when (val failure = e.failure) {
            is TransportFailure.Tls.ServerCertificateRejected -> Untrusted(TrustFailure.Chain(failure.rejection))
            is TransportFailure.Tls.CertificateHashPinning -> Untrusted(TrustFailure.Pin(failure.failure))
            is TransportFailure.Tls.ClientCertificateRejected, is TlsFault.CertificateInvalid ->
                Untrusted(TrustFailure.Chain(PeerCertificateRejection.RejectedByVerifier(e.message.orEmpty())))
            else -> NotAccepted(failure)
        }
    }

/**
 * How a link that threw [e] while open ended. Only an I/O failure ([TransportException]) is the link's; anything else
 * thrown is a bug here: `End.Threw` holding it.
 */
@InternalSocketApi
fun linkEnd(e: Throwable): End =
    if (e !is TransportException) {
        End.Threw(e)
    } else {
        when (val failure = e.failure) {
            is TransportFailure.Closed.ConnectionReset, is TransportFailure.Closed.BrokenPipe -> LinkFailures.peerReset
            is TransportFailure.Closed.LinkLost -> End.Lost(failure.kind)
            TransportFailure.Closed.EndUnconfirmed -> End.Lost(LossKind.EndUnconfirmed)
            else -> End.Lost(LossKind.Other)
        }
    }
