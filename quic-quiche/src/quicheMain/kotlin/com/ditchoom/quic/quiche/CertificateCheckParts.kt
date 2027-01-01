package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TrustedRoots

/**
 * The lists of certificates of which the server's own must be one, each on its own: that of the check, and that of a WebTransport session beside a
 * check of the app's. None is empty; there is none when no certificate is named.
 */
@OptIn(InsecureTlsApi::class)
internal fun certificatesNamed(options: QuicClientOptions): List<List<CertificateHash>> =
    listOf(
        when (val check = options.certificateCheck) {
            is CertificateCheck.ShortLivedCertificate -> check.hashes
            is CertificateCheck.Required,
            is CertificateCheck.PinnedKey,
            is CertificateCheck.VerifiersOnly,
            CertificateCheck.Skipped,
            -> emptyList()
        },
        options.sessionHashes,
    ).filter { it.isNotEmpty() }

/** The app's own checks, in the order they are asked. */
@OptIn(InsecureTlsApi::class)
internal fun verifiersOf(options: QuicClientOptions): List<ServerCertVerifier> =
    when (val check = options.certificateCheck) {
        is CertificateCheck.Required -> check.verifiers
        is CertificateCheck.PinnedKey -> check.verifiers
        is CertificateCheck.ShortLivedCertificate -> check.verifiers
        is CertificateCheck.VerifiersOnly -> check.verifiers
        CertificateCheck.Skipped -> emptyList()
    }

/** The roots a chain is checked against: [Checked], or [NoChain] where none is looked at. */
internal sealed interface RootsAsked {
    /** A chain has to lead to one of the roots of [check]. */
    class Checked(
        val check: CertificateCheck.Required,
    ) : RootsAsked

    /** No chain is checked. */
    data object NoChain : RootsAsked
}

@OptIn(InsecureTlsApi::class)
internal fun rootsAsked(options: QuicClientOptions): RootsAsked =
    when (val check = options.certificateCheck) {
        is CertificateCheck.Required -> RootsAsked.Checked(check)
        is CertificateCheck.PinnedKey,
        is CertificateCheck.ShortLivedCertificate,
        is CertificateCheck.VerifiersOnly,
        CertificateCheck.Skipped,
        -> RootsAsked.NoChain
    }

/** The PEM of the authorities the app named in [roots], a block each; empty when it named none. */
internal fun namedAnchors(roots: TrustedRoots): List<String> =
    when (roots) {
        TrustedRoots.System -> emptyList()
        is TrustedRoots.Only -> roots.certificates
        is TrustedRoots.SystemAnd -> roots.certificates
    }
