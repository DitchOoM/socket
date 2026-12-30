@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.quic.trust

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.outcome.Value
import kotlin.time.Instant

/**
 * A client's own check of the server's certificate chain, run once the handshake completes and before the
 * connection is handed to the caller. Part of a [QuicCertificateCheck].
 *
 * Beside a chain or a pin it is additive: it sees only a server the rest accepted, so it can narrow trust but never widen it.
 * A pin compares the key of [PeerCertificateChain.leaf]: the other certificates are what the server sent, and need not be on the path
 * that was validated. To require a CA, use [QuicCertificateCheck.Required.withRoots]. In a [QuicCertificateCheck.VerifiersOnly] the
 * verifiers are the only check.
 *
 * A rejection fails the connect with [Untrusted][com.ditchoom.transport.Untrusted]. A resumed connection's server sends no certificate: the verifiers are asked again,
 * about the chain that the session's first handshake received. A session is resumed only by a connection with the same verifiers (by `equals`),
 * so give the same verifier to each connection to the same server: a new lambda each time makes each handshake a full one.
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

    /** Not trusted, for [reason], which the connect's [Untrusted][com.ditchoom.transport.Untrusted] carries. */
    @Value
    class Rejected(
        val reason: String,
    ) : ServerCertVerdict
}
