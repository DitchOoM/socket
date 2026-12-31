package com.ditchoom.transport.tls

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Value
import kotlin.time.Instant

/**
 * A client's own check of the server's certificates, asked before the connection is handed to the caller. Part of a [CertificateCheck].
 *
 * Beside a chain or a pin it is additive: it sees only a server the rest accepted, so it can narrow trust but never widen it. The certificates
 * it is shown are what the server sent, and all but the first need not be on the path that was checked: to require an authority use
 * [CertificateCheck.Required.withRoots], to require a key [CertificateCheck.Required.withPins]. In a [CertificateCheck.VerifiersOnly] the
 * verifiers are the only check.
 *
 * A rejection fails the connect with [Untrusted][com.ditchoom.transport.Untrusted], and so does a verifier that throws. It is asked on every
 * connection: one that would resume a session either asks it about the certificates of the first handshake or makes a full handshake.
 */
fun interface ServerCertVerifier {
    suspend fun verify(chain: PeerCertificateChain): ServerCertVerdict
}

/**
 * The server's [certificates] as DER, its own first, in the order it sent them. They are read-only views valid only during
 * [ServerCertVerifier.verify]; copy what must outlive it.
 */
class PeerCertificateChain(
    /** The name the connection asked for: what the server's own certificate has to be valid for. */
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

    /** Not trusted, for [reason], which the connect's [Untrusted][com.ditchoom.transport.Untrusted] carries. */
    @Value
    class Rejected(
        val reason: String,
    ) : ServerCertVerdict
}
