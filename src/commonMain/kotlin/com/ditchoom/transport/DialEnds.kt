@file:OptIn(ExperimentalSansIoApi::class, InternalSocketApi::class)

package com.ditchoom.transport

import com.ditchoom.address.Dialed
import com.ditchoom.io.LinkFailures
import com.ditchoom.outcome.End
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.LossCause
import com.ditchoom.outcome.LossKind
import com.ditchoom.sansio.ExperimentalSansIoApi

/**
 * Why a dial that threw [e] made no link. Only a socket's own failure (a [TransportException]) is the network's; anything else
 * thrown is a bug here: [OwnCodeThrew] holding it.
 */
@InternalSocketApi
fun dialEnd(
    e: Throwable,
    dialed: Dialed,
): NotOpened =
    if (e !is TransportException) {
        OwnCodeThrew(e)
    } else {
        when (val failure = e.failure) {
            // A certificate that is not trusted is its own leaf: it ends the one dial, and a session looks again, slowly.
            is TransportFailure.Tls.ServerCertificateRejected -> Untrusted(TrustFailure.Chain(failure.rejection))
            is TransportFailure.Tls.CertificateHashPinning -> Untrusted(TrustFailure.Hash(failure.failure))
            is TransportFailure.Tls.KeyNotPinned -> Untrusted(TrustFailure.Key(failure.onThePath, failure.pinned))
            // The refusal of OUR (the dialing client's) certificate: its typed rejection, as it was said (its words are about the client's chain).
            is TransportFailure.Tls.ClientCertificateRejected -> Untrusted(TrustFailure.Chain(failure.rejection))
            is TlsFault.CertificateInvalid ->
                Untrusted(TrustFailure.Chain(PeerCertificateRejection.RejectedByVerifier(e.message.orEmpty())))
            is TransportFailure.Connect -> NotOpened(failure, failure.dialed)
            else -> NotOpened(failure, dialed)
        }
    }

/** [dialEnd] for a datagram socket's open or lookup: what a datagram socket can say ([UdpNotOpened]); anything else is told as an engine's defect. */
@InternalSocketApi
fun udpDialEnd(
    e: Throwable,
    dialed: Dialed,
): UdpNotOpened = udpNotOpenedOf(dialEnd(e, dialed), dialed)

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
            is TransportFailure.Tls.CertificateHashPinning -> Untrusted(TrustFailure.Hash(failure.failure))
            is TransportFailure.Tls.KeyNotPinned -> Untrusted(TrustFailure.Key(failure.onThePath, failure.pinned))
            // The refusal of a CLIENT's, by this server, certificate: its typed rejection, as it was said (its words are about the client's chain).
            is TransportFailure.Tls.ClientCertificateRejected -> Untrusted(TrustFailure.Chain(failure.rejection))
            is TlsFault.CertificateInvalid ->
                Untrusted(TrustFailure.Chain(PeerCertificateRejection.RejectedByVerifier(e.message.orEmpty())))
            else -> NotAccepted(failure)
        }
    }

/**
 * How a link that threw [e] while open ended. Only an I/O failure ([TransportException]) is the link's; anything else
 * thrown is a bug here: `End.Threw` holding it. A TLS alert of the peer on the open link ends it as [TlsLoss] says:
 * `why` names the alert, and the kind what it means (TLS 1.3 sends a refused client certificate only after the dial returned).
 * Every branch is listed, the TLS ones too: a failure added to the tree is a compile error here, not a quiet `Lost(Other)`.
 */
@InternalSocketApi
fun linkEnd(e: Throwable): End =
    if (e !is TransportException) {
        End.Threw(e)
    } else {
        when (val failure = e.failure) {
            is TransportFailure.Closed -> closedEnd(failure)
            is TransportFailure.Tls -> tlsEnd(failure)
            is TransportFailure.Connect,
            is TransportFailure.Listen,
            is TransportFailure.UnknownHost,
            is TransportFailure.Timeout,
            is TransportFailure.Resource,
            is TransportFailure.Io,
            -> End.Lost(LossKind.Other, LossCause.Failed(failure))
        }
    }

private fun closedEnd(failure: TransportFailure.Closed): End =
    when (failure) {
        is TransportFailure.Closed.ConnectionReset, is TransportFailure.Closed.BrokenPipe -> LinkFailures.peerReset
        is TransportFailure.Closed.LinkLost -> End.Lost(failure.why)
        is TransportFailure.Closed.NetworkLost -> failure.asEnd()
        TransportFailure.Closed.EndUnconfirmed -> End.Lost(LossKind.EndUnconfirmed)
        // Closed under its reader: to the reader the link is gone, and nothing is wrong with it.
        else -> if (failure.kind is FailureKind.Stopped) End.Lost(LossKind.Other) else End.Lost(LossKind.Other, LossCause.Failed(failure))
    }

internal fun tlsEnd(failure: TransportFailure.Tls): End =
    when (failure) {
        is TlsFault.RefusedByPeer -> TlsLoss.endedBy(failure.alert.evidenceFrom(failure.peer))
        is TlsFault.RefusedByPeerAs -> TlsLoss.endedByOneOf(failure.oneOf, failure.peer)
        is TlsFault.HandshakeFailed,
        is TlsFault.CertificateInvalid,
        is TlsFault.Platform,
        is TlsFault.IdentityNotMade,
        is TlsFault.IoFailed,
        is TlsFault.HandshakeTimedOut,
        is TlsFault.SetupFailed,
        is TlsFault.TrustStoreNotLoaded,
        is TlsFault.SystemRootsNotListed,
        is TlsFault.ApplicationProtocolNotOffered,
        TlsFault.ApplicationProtocolUnrecognised,
        is TlsFault.NotATlsVersion,
        is TlsFault.NotATlsWireVersion,
        is TlsFault.CertificateTooLarge,
        is TlsFault.ServerNameNotTaken,
        TlsFault.NotBuiltYet,
        is TransportFailure.Tls.NoApplicationProtocol,
        is TransportFailure.Tls.CertificateHashPinning,
        is TransportFailure.Tls.KeyNotPinned,
        is TransportFailure.Tls.ServerCertificateRejected,
        is TransportFailure.Tls.ClientCertificateRejected,
        is TransportFailure.Tls.IdentityUnusable,
        -> End.Lost(LossKind.Other, LossCause.Failed(failure))
    }

/** What a read or a write of a connection answers that lost the network it was put on. */
@InternalSocketApi
fun TransportFailure.Closed.NetworkLost.asEnd(): End.Lost = End.Lost(LossKind.NetworkGone, LossCause.Failed(this))
