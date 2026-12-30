package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.quic.trust.ServerRoots
import com.ditchoom.transport.InsecureTlsApi
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.ClientTrust

/** The pinned certificates the server's own must be one of; empty when none is pinned. */
@OptIn(InsecureTlsApi::class)
internal fun pinnedLeaves(options: QuicClientOptions): List<CertificateHash> =
    when (val check = options.certificateCheck) {
        is QuicCertificateCheck.Required ->
            when (val pins = check.pins) {
                LeafPins.None -> emptyList()
                is LeafPins.AnyOf -> pins.hashes
            }
        is QuicCertificateCheck.PinnedOnly -> check.pins.hashes
        is QuicCertificateCheck.VerifiersOnly, QuicCertificateCheck.Skipped -> emptyList()
    }

/** The app's own checks, in the order they are asked. */
@OptIn(InsecureTlsApi::class)
internal fun verifiersOf(options: QuicClientOptions): List<ServerCertVerifier> =
    when (val check = options.certificateCheck) {
        is QuicCertificateCheck.Required -> check.verifiers
        is QuicCertificateCheck.PinnedOnly -> check.verifiers
        is QuicCertificateCheck.VerifiersOnly -> check.verifiers
        QuicCertificateCheck.Skipped -> emptyList()
    }

/** The roots a chain is checked against: [Checked], or [NoChain] where none is looked at. */
internal sealed interface RootsAsked {
    /** A chain has to lead to one of [roots]. */
    class Checked(
        val roots: ServerRoots,
    ) : RootsAsked

    /** No chain is checked. */
    data object NoChain : RootsAsked
}

@OptIn(InsecureTlsApi::class)
internal fun rootsAsked(options: QuicClientOptions): RootsAsked =
    when (val check = options.certificateCheck) {
        is QuicCertificateCheck.Required -> RootsAsked.Checked(check.roots)
        is QuicCertificateCheck.PinnedOnly, is QuicCertificateCheck.VerifiersOnly, QuicCertificateCheck.Skipped -> RootsAsked.NoChain
    }

/** The PEM of the anchors the caller named, a block each; empty when it named none. */
internal fun namedAnchors(options: QuicClientOptions): List<String> =
    when (val asked = rootsAsked(options)) {
        RootsAsked.NoChain -> emptyList()
        is RootsAsked.Checked -> anchorsIn(asked.roots)
    }

/** The PEM of the authorities a server checks its clients' certificates against, a block each; empty when it asks for none. */
internal fun namedAnchors(auth: ClientAuth): List<String> =
    when (auth) {
        ClientAuth.None -> emptyList()
        is ClientAuth.Optional -> anchorsIn(rootsOf(auth.trust))
        is ClientAuth.Required -> anchorsIn(rootsOf(auth.trust))
    }

internal fun rootsOf(trust: ClientTrust): ServerRoots =
    QuicCertificateCheck.Required.Default
        .withRoots(trust)
        .roots

private fun anchorsIn(roots: ServerRoots): List<String> =
    when (roots) {
        is ServerRoots.Anchors -> roots.certificates
        ServerRoots.System -> emptyList()
    }
