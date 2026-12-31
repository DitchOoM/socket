package com.ditchoom.transport.tls

import com.ditchoom.outcome.Value
import com.ditchoom.transport.InsecureTlsApi

/**
 * How a client checks that it talks to the right server: one value, for every protocol whose server shows a certificate. Each case names
 * everything that decides, so nothing that was asked for is left out without a word.
 *
 * ```kotlin given="roots: TrustedRoots, current: KeyPin, next: KeyPin, hash: CertificateHash"
 * CertificateCheck.Required.Default                                        // the system's roots and the server's name
 * CertificateCheck.Required.Default.withRoots(roots)                       // an authority of your own (TrustedRoots.only)
 * CertificateCheck.Required.Default.withPins(KeyPins.of(current, next))    // the chain, the name and one of two keys
 * CertificateCheck.PinnedKey.of(KeyPins.of(current))                       // a device with a self-signed certificate
 * CertificateCheck.ShortLivedCertificate.of(hash)                          // as a browser's serverCertificateHashes
 * ```
 *
 * Two checks are equal when they ask the same: a session won under one is resumed only by a connection with an equal one. A verifier is equal
 * to itself, unless its class says otherwise.
 */
sealed interface CertificateCheck {
    /**
     * The chain must lead to one of [roots] and be valid now, and the certificate must name the host if [hostname] asks for that. Then the
     * checked path must hold one of [pins], if there are any, and each of [verifiers] must agree. Nothing replaces anything else.
     */
    @Value
    class Required private constructor(
        /** What the chain has to lead to. */
        val roots: TrustedRoots,
        /** Whether the certificate has to name the host. */
        val hostname: HostnameCheck,
        /**
         * The keys of which one must be on the path that was checked, from the server's own certificate to the root. A certificate that the server
         * sent and that is not on that path does not count (RFC 7469 section 2.6).
         */
        val pins: KeyPins,
        /** The app's own checks, asked in order once the rest passed; the first rejection fails the connect. */
        val verifiers: List<ServerCertVerifier>,
    ) : CertificateCheck {
        /** This check against [roots], in place of those it had. */
        fun withRoots(roots: TrustedRoots): Required = Required(roots, hostname, pins, verifiers)

        /** This check looking at the name as [check] says. */
        fun withHostnameCheck(check: HostnameCheck): Required = Required(roots, check, pins, verifiers)

        /** This check asking for one of [pins], in place of those it had. */
        fun withPins(pins: KeyPins): Required = Required(roots, hostname, pins, verifiers)

        /** This check asking [verifiers], in place of those it had. */
        fun withVerifiers(verifiers: List<ServerCertVerifier>): Required = Required(roots, hostname, pins, verifiers.toList())

        companion object {
            /** The system's roots and the server's name; no pin and no verifier. */
            val Default: Required = Required(TrustedRoots.System, HostnameCheck.Required, KeyPins.None, emptyList())
        }
    }

    /**
     * The key of the server's own certificate must be one of [pins], and nothing else is looked at: not the chain, not the name, not the validity
     * period. It fits a device with a self-signed certificate. Another certificate that the server sends does not count, whatever its key.
     */
    @Value
    class PinnedKey private constructor(
        /** The keys the server's own must be one of. */
        val pins: KeyPins.AnyOf,
        /** The app's own checks, asked in order once a pin matched; the first rejection fails the connect. */
        val verifiers: List<ServerCertVerifier>,
    ) : CertificateCheck {
        /** This check asking [verifiers], in place of those it had. */
        fun withVerifiers(verifiers: List<ServerCertVerifier>): PinnedKey = PinnedKey(pins, verifiers.toList())

        companion object {
            /** One of [pins], and nothing else. */
            fun of(pins: KeyPins.AnyOf): PinnedKey = PinnedKey(pins, emptyList())
        }
    }

    /**
     * The server's own certificate must be one of [hashes], and no chain and no name is looked at: what a browser does for W3C WebTransport's
     * `serverCertificateHashes`. W3C's rules for such a certificate are checked too: valid now, issued for 14 days or less, and an ECDSA P-256 key
     * named by its curve. So a usual certificate of 90 days is refused though its hash matches: [PinnedKey] is for that.
     */
    @Value
    class ShortLivedCertificate private constructor(
        /** The certificates the server's own must be one of. */
        val hashes: List<CertificateHash>,
        /** The app's own checks, asked in order once a hash matched; the first rejection fails the connect. */
        val verifiers: List<ServerCertVerifier>,
    ) : CertificateCheck {
        /** This check asking [verifiers], in place of those it had. */
        fun withVerifiers(verifiers: List<ServerCertVerifier>): ShortLivedCertificate = ShortLivedCertificate(hashes, verifiers.toList())

        companion object {
            /** [first] or one of [more], and nothing else. */
            fun of(
                first: CertificateHash,
                vararg more: CertificateHash,
            ): ShortLivedCertificate = ShortLivedCertificate(listOf(first, *more).distinct(), emptyList())
        }
    }

    /**
     * Only the app's own [verifiers] decide, of which there is at least one. Nothing else is checked: not the chain, not the validity period, not
     * the name. A verifier that accepts everything is as open as [Skipped], so this needs the same marker.
     */
    @InsecureTlsApi
    @Value
    class VerifiersOnly private constructor(
        /** Asked in order; the first rejection fails the connect. */
        val verifiers: List<ServerCertVerifier>,
    ) : CertificateCheck {
        companion object {
            /** [first], then each of [more]. */
            fun of(
                first: ServerCertVerifier,
                vararg more: ServerCertVerifier,
            ): VerifiersOnly = VerifiersOnly(listOf(first, *more))
        }
    }

    /** Any certificate is accepted, whatever its chain, validity or name. For development and testing only. */
    @InsecureTlsApi
    data object Skipped : CertificateCheck
}

/** Whether the server certificate's name must cover the host the client connected to. */
enum class HostnameCheck {
    /**
     * One of the certificate's subject alternative names must be the host (RFC 9525): an address as an address, a name as itself or one label
     * under a `*.`. A common name is not looked at, except by native Linux for a certificate without subject alternative names.
     */
    Required,

    /** Any name is accepted; the certificate chain is still checked. */
    @InsecureTlsApi
    Skipped,
}
