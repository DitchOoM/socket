package com.ditchoom.quic.trust

import com.ditchoom.outcome.Value
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.transport.InsecureTlsApi
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.ClientTrust

/**
 * How a client checks that it talks to the right server: one value, set with `withCertificateCheck`. Each case names everything that decides,
 * so nothing that was asked for is left out without a word.
 *
 * ```kotlin given="pem: ReadBuffer, current: CertificateHash, next: CertificateHash, hash: CertificateHash"
 * QuicCertificateCheck.Required.Default                                                    // the system's roots and the server's name
 * QuicCertificateCheck.Required.Default.withRoots(ClientTrust.Anchors(pem))                // an authority of your own, and no other
 * QuicCertificateCheck.Required.Default.withPins(LeafPins.AnyOf.of(current, next))         // the chain, the name and one of two certificates
 * QuicCertificateCheck.PinnedOnly.of(LeafPins.AnyOf.of(hash))                              // that certificate alone, as WebTransport's serverCertificateHashes
 * ```
 *
 * TCP's is [com.ditchoom.transport.tls.CertificateCheck], with the same words. QUIC checks the certificate's name whenever it checks the
 * chain: for a server whose certificate has another name, use [PinnedOnly].
 */
sealed interface QuicCertificateCheck {
    /**
     * The chain must lead to one of [roots], be within its validity period and name the host. Then one of [pins] must match, if there are any,
     * and each of [verifiers] must agree. The default, with the system's roots, no pin and no verifier: [Default].
     */
    @Value
    class Required private constructor(
        /** What the chain has to lead to. */
        val roots: ServerRoots,
        /** The certificates the server's own must be one of, beside the check of its chain. */
        val pins: LeafPins,
        /** The app's own checks, asked in order once the rest passed; the first rejection fails the connect. */
        val verifiers: List<ServerCertVerifier>,
    ) : QuicCertificateCheck {
        /** This check against the roots of [trust], whose PEM is copied here, so its buffer may be freed then. */
        fun withRoots(trust: ClientTrust): Required =
            Required(
                when (trust) {
                    ClientTrust.System -> ServerRoots.System
                    is ClientTrust.Anchors -> ServerRoots.Anchors(pemCertificates(trust.pem))
                },
                pins,
                verifiers,
            )

        /**
         * This check asking for one of [pins] as well. A self-signed certificate is refused though its hash matches, because its chain leads
         * nowhere: [PinnedOnly] is for that. The chain is judged as without a pin, by the system where the
         * system judges, and both have to accept.
         */
        fun withPins(pins: LeafPins): Required = Required(roots, pins, verifiers)

        /** This check asking [verifiers], in place of those it had. */
        fun withVerifiers(verifiers: List<ServerCertVerifier>): Required = Required(roots, pins, verifiers.toList())

        companion object {
            /** The system's roots, no pin and no verifier. */
            val Default: Required = Required(ServerRoots.System, LeafPins.None, emptyList())
        }
    }

    /**
     * The server's own certificate must be one of [pins], and no chain and no name is looked at: what a browser does for W3C WebTransport's
     * `serverCertificateHashes`. It can vouch for a self-signed or short-lived certificate with no authority at all.
     *
     * The rules W3C has for such a certificate are checked too, on every platform with a QUIC engine: valid now, issued for 14 days or less,
     * and an ECDSA P-256 key named by its curve. A certificate that matches and breaks one is refused with a
     * [com.ditchoom.transport.CertificateHashPinningFailure]: `NotTemporallyValid`, `ValidityPeriodTooLong`, `UnsupportedPublicKey`, or
     * `CertificateParseFailed` for one that cannot be read. The same rules hold for the pins of [Required].
     */
    @Value
    class PinnedOnly private constructor(
        /** The certificates the server's own must be one of. */
        val pins: LeafPins.AnyOf,
        /** The app's own checks, asked in order once a pin matched; the first rejection fails the connect. */
        val verifiers: List<ServerCertVerifier>,
    ) : QuicCertificateCheck {
        /** This check asking [verifiers], in place of those it had. */
        fun withVerifiers(verifiers: List<ServerCertVerifier>): PinnedOnly = PinnedOnly(pins, verifiers.toList())

        companion object {
            /** One of [pins], and nothing else. */
            fun of(pins: LeafPins.AnyOf): PinnedOnly = PinnedOnly(pins, emptyList())
        }
    }

    /**
     * Only the app's own [verifiers] decide, of which there is at least one. Nothing else is checked: not the chain, not the validity period, not
     * the name. A verifier that accepts everything is as open as [Skipped].
     */
    @Value
    class VerifiersOnly private constructor(
        /** Asked in order; the first rejection fails the connect. */
        val verifiers: List<ServerCertVerifier>,
    ) : QuicCertificateCheck {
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
    data object Skipped : QuicCertificateCheck
}

/** What a server's chain has to lead to ([QuicCertificateCheck.Required.roots]). */
sealed interface ServerRoots {
    /**
     * The JVM trust store (`cacerts`), the system CA bundle on Linux (with what the environment's `SSL_CERT_FILE` and `SSL_CERT_DIR` name), on
     * Android the platform's trust manager with the app's network security configuration, and with Kotlin/Native on Apple the system's own
     * trust through Security.framework: keychain, MDM and user roots, OS revocation and certificate transparency. Where the JVM or Linux has no
     * certificate at all a connect is refused ([com.ditchoom.quic.QuicRefusal.Platform.NoSystemRoots]).
     */
    data object System : ServerRoots

    /**
     * Only the certificates the app named ([QuicCertificateCheck.Required.withRoots]): nothing the system trusts counts beside them. Each must
     * be a CA certificate (`basicConstraints` `CA:TRUE`). A PEM without a certificate in it is refused at the connect
     * ([com.ditchoom.quic.QuicRefusal.Option.Trust.NoCertificate]).
     */
    @Value
    class Anchors internal constructor(
        /** A PEM block each: what the engine loads. */
        @InternalQuicApi val certificates: List<String>,
    ) : ServerRoots {
        override fun toString(): String = "Anchors(${certificates.size} certificates)"
    }
}

/** The certificates a server's own must be one of, by hash. */
sealed interface LeafPins {
    /** No certificate is pinned. */
    data object None : LeafPins

    /** Any one of [hashes], of which there is at least one. */
    @Value
    class AnyOf private constructor(
        val hashes: List<CertificateHash>,
    ) : LeafPins {
        /** These and [hashes], each once. */
        @InternalQuicApi
        fun plus(hashes: List<CertificateHash>): AnyOf = AnyOf((this.hashes + hashes).distinct())

        /** What [of] made of a list: the pins, or the refusal of an empty one. */
        sealed interface Made {
            /** [pins] are the pins asked for. */
            @Value
            class Ok(
                val pins: AnyOf,
            ) : Made

            /** The list was empty, and a check against no certificate would refuse every server. [None] is no pin. */
            data object Empty : Made
        }

        companion object {
            /** [first] or one of [more]. */
            fun of(
                first: CertificateHash,
                vararg more: CertificateHash,
            ): AnyOf = AnyOf(listOf(first, *more).distinct())

            /** One of [hashes], or [Made.Empty]. */
            fun of(hashes: List<CertificateHash>): Made = if (hashes.isEmpty()) Made.Empty else Made.Ok(AnyOf(hashes.distinct()))
        }
    }
}
