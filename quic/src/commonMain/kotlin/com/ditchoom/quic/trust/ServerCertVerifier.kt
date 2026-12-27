@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.quic.trust

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Value
import com.ditchoom.quic.QuicOptions
import kotlin.time.Instant

/**
 * A client's own check of the server's certificate chain, run once the handshake completes and before the
 * connection is handed to the caller. Set through [QuicOptions.serverCertVerifiers].
 *
 * Additive: with [QuicOptions.certificateCheck] required, the platform validates the chain first and a verifier only
 * sees a chain it accepted, so a verifier can narrow trust but never widen it. A pin compares the key of
 * [PeerCertificateChain.leaf]: the other certificates are what the server sent, and need not be on the path
 * that was validated. To require a CA, use [QuicOptions.trust]. With the check skipped, the verifiers are the only check.
 *
 * A rejection throws [ServerCertificateRejectedException]. A resumed connection presents no certificate,
 * so verifiers are not consulted for it.
 */
fun interface ServerCertVerifier {
    suspend fun verify(chain: PeerCertificateChain): ServerCertVerdict
}

/**
 * The server's [certificates] as DER, leaf first, in the order it sent them (RFC 8446 §4.4.2). They are
 * read-only views valid only during [ServerCertVerifier.verify]; copy what must outlive it.
 */
class PeerCertificateChain(
    /** The name the connection asked for (TLS SNI): what the leaf has to be valid for. */
    val serverName: String,
    val certificates: List<ReadBuffer>,
    /** The connection's notion of now, for validity-window checks. */
    val now: Instant,
) {
    /** The server's own certificate. */
    val leaf: ReadBuffer get() = certificates.first()
}

/** A [ServerCertVerifier]'s answer. */
sealed interface ServerCertVerdict {
    data object Trusted : ServerCertVerdict

    /** Not trusted, for [reason], which the connect's [ServerCertificateRejectedException] carries. */
    @Value
    class Rejected(
        val reason: String,
    ) : ServerCertVerdict
}

/**
 * What [com.ditchoom.transport.tls.ClientTrust.System] is for a Kotlin/Native client on macOS and iOS ([QuicOptions.trust]). Another
 * platform refuses [BundledMozillaRoots] ([com.ditchoom.quic.QuicRefusal.Option.Trust.BundledRootsNotUsed]).
 */
sealed interface AppleTrustSource {
    /**
     * The system's trust, asked through Security.framework with an SSL policy for the server name: roots an
     * administrator or the user added (on macOS in the keychain, with their trust settings), OS revocation and
     * certificate transparency apply. The default.
     */
    data object SystemTrustStore : AppleTrustSource

    /**
     * The Mozilla root bundle compiled into this library, loaded into BoringSSL. Ignores MDM and user roots
     * and OS revocation; as fresh as the library build.
     */
    data object BundledMozillaRoots : AppleTrustSource
}
