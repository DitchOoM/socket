package com.ditchoom.quic.quiche

import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.transport.InsecureTlsApi
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ClientAuth
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.KeyPins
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
    /** A chain has to lead to one of [roots]. */
    class Checked(
        val roots: TrustedRoots,
    ) : RootsAsked

    /** No chain is checked. */
    data object NoChain : RootsAsked
}

@OptIn(InsecureTlsApi::class)
internal fun rootsAsked(options: QuicClientOptions): RootsAsked =
    when (val check = options.certificateCheck) {
        is CertificateCheck.Required -> RootsAsked.Checked(check.roots)
        is CertificateCheck.PinnedKey,
        is CertificateCheck.ShortLivedCertificate,
        is CertificateCheck.VerifiersOnly,
        CertificateCheck.Skipped,
        -> RootsAsked.NoChain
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
        is ClientAuth.Optional -> anchorsIn(auth.trust)
        is ClientAuth.Required -> anchorsIn(auth.trust)
    }

private fun anchorsIn(roots: TrustedRoots): List<String> =
    when (roots) {
        TrustedRoots.System -> emptyList()
        is TrustedRoots.Only -> roots.certificates
        is TrustedRoots.SystemAnd -> roots.certificates
    }

/** Whether the engine makes the whole of [check]. What it does not is refused before anything is dialled, and never made in part. */
@OptIn(InsecureTlsApi::class)
internal fun isBuilt(check: CertificateCheck): Boolean =
    when (check) {
        is CertificateCheck.Required ->
            check.roots !is TrustedRoots.SystemAnd && check.hostname == HostnameCheck.Required && check.pins == KeyPins.None
        is CertificateCheck.PinnedKey -> false
        is CertificateCheck.ShortLivedCertificate, is CertificateCheck.VerifiersOnly, CertificateCheck.Skipped -> true
    }
