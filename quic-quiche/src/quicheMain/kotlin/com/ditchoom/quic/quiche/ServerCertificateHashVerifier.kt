@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose
@file:OptIn(kotlin.time.ExperimentalTime::class)

package com.ditchoom.quic.quiche

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.toHexString
import com.ditchoom.quic.CertificateHashVerification
import com.ditchoom.quic.X509PinFields
import com.ditchoom.quic.checkServerCertificatePinConstraints
import com.ditchoom.transport.CertificateHashPinningFailure
import com.ditchoom.transport.TransportException
import com.ditchoom.transport.TransportFailure
import com.ditchoom.transport.tls.CertificateHash
import kotlin.time.Instant

/** SHA-256 digest length in bytes — the only algorithm `serverCertificateHashes` defines. */
private const val SHA256_DIGEST_BYTES = 32

// W3C serverCertificateHashes pins the leaf certificate, which is small; start modest and only grow if
// quiche reports a larger DER. The cap guards against a pathological/hostile size (a real leaf is < 4 KiB).
private const val INITIAL_PEER_CERT_CAPACITY = 2048
private const val MAX_PEER_CERT_CAPACITY = MAX_CERT_CAPACITY

/**
 * Enforce W3C `serverCertificateHashes` leaf-certificate pinning post-handshake (Option 1), shared by
 * every quiche connect path. No-op
 * when no hashes are pinned. Reads the peer's leaf DER via [readPeerCertDer] (which routes through the
 * driver loop, serialized with all other conn access), hashes it (SHA-256) and compares against [pinned].
 * On any failure it [closeConnection]s and throws [TransportFailure.Tls.CertificateHashPinning] (with a structured
 * [CertificateHashPinningFailure]), so an unverified connection is never handed back.
 *
 * [readPeerCertDer] is snprintf-style: copies the DER into the buffer it is handed when it fits within
 * `capacity` and returns its length; returns a larger length (no copy) when it does not fit; 0 = no cert.
 * It takes the **buffer**, not its address: quiche writes into that memory on the driver loop, so what
 * keeps it mapped has to travel with the address (see [QuicheMemory]).
 *
 * Under the default [CertificateHashVerification.HashOnly] the quiche handshake ran with `verify_peer`
 * off (see [applyQuicOptions]); this leaf-hash match is the sole trust check, matching the browser.
 *
 * Once the hash matches, the W3C `serverCertificateHashes` certificate constraints (validity ≤ 14 days,
 * currently valid, ECDSA P-256) are enforced with [parseLeafFields]: `java.security` on JVM/Android
 * ([parsePinnedLeafFieldsJvm]), BoringSSL via cinterop on Linux (`parsePinnedLeafFieldsLinux`), and the shared
 * structural DER walk ([parsePinnedLeafFieldsDer]) on Apple. A parser that returns `null` on a leaf that already
 * hash-matched is a fail-closed [CertificateHashPinningFailure.CertificateParseFailed].
 */
internal suspend fun verifyServerCertificateHashes(
    pinned: List<CertificateHash>,
    bufferFactory: BufferFactory,
    readPeerCertDer: suspend (der: PlatformBuffer, capacity: Int) -> Int,
    closeConnection: suspend () -> Unit,
    parseLeafFields: (der: ReadBuffer) -> X509PinFields?,
    now: Instant,
) {
    if (pinned.isEmpty()) return
    try {
        var capacity = INITIAL_PEER_CERT_CAPACITY
        while (true) {
            val derBuf = bufferFactory.allocate(capacity.bytes)
            try {
                val len = readPeerCertDer(derBuf, capacity)
                when {
                    len <= 0 -> throw TransportException(
                        TransportFailure.Tls.CertificateHashPinning(CertificateHashPinningFailure.NoPeerCertificate),
                    )
                    len > capacity -> {
                        // snprintf-style: the DER did not fit; grow (bounded) and re-read. A certificate
                        // larger than the (already generous) cap can't be obtained to verify — fail closed.
                        if (len > MAX_PEER_CERT_CAPACITY) {
                            throw TransportException(
                                TransportFailure.Tls.CertificateHashPinning(
                                    CertificateHashPinningFailure.CertificateTooLarge(len.bytes, MAX_PEER_CERT_CAPACITY.bytes),
                                ),
                            )
                        }
                        capacity = len
                        continue
                    }
                    else -> {
                        derBuf.position(len)
                        derBuf.resetForRead()
                        val match = matchLeafHash(derBuf, pinned, bufferFactory)
                        if (!match.matched) {
                            throw TransportException(
                                TransportFailure.Tls.CertificateHashPinning(
                                    CertificateHashPinningFailure.HashMismatch(pinned.size, match.computedLeafHash),
                                ),
                            )
                        }
                        // The leaf is the operator's own pinned cert; enforce the W3C constraints on it so
                        // native accepts exactly what a browser would. `matchLeafHash` is non-consuming;
                        // rewind to the DER start (position 0) — keeping the limit at `len` — before parsing.
                        derBuf.position(0)
                        val fields =
                            parseLeafFields(derBuf)
                                ?: throw TransportException(
                                    TransportFailure.Tls.CertificateHashPinning(
                                        CertificateHashPinningFailure.CertificateParseFailed("native X.509 parser returned no fields"),
                                    ),
                                )
                        checkServerCertificatePinConstraints(fields, now)?.let {
                            throw TransportException(TransportFailure.Tls.CertificateHashPinning(it))
                        }
                        return
                    }
                }
            } finally {
                derBuf.freeNativeMemory()
            }
        }
    } catch (t: Throwable) {
        // Verification failed (or the read errored) — never return an unverified connection.
        val _ = runCatching { closeConnection() } // the refusal that follows is the answer
        throw t
    }
}

/** Result of hashing the leaf DER once: whether it matched a pin, plus the algorithm-prefixed hex of the
 *  computed digest (for [CertificateHashPinningFailure.HashMismatch]). */
internal class LeafHashMatch(
    val matched: Boolean,
    val computedLeafHash: String,
)

/**
 * Compute the SHA-256 of [leafCertDer]'s remaining bytes **once** (W3C `serverCertificateHashes`), compare
 * it to each pinned [hashes] entry via [ReadBuffer.contentEquals], and return both the verdict and the
 * `"sha-256:<hex>"` of the leaf. Non-consuming on [leafCertDer] and every pinned hash. Only `"sha-256"`
 * is supported (enforced by [CertificateHash]).
 *
 * [bufferFactory] supplies a scratch buffer for the digest; it is freed before returning. [sha256Into] is
 * the per-backend native digest (JCA `MessageDigest` on JVM/Android; the already-linked BoringSSL via
 * cinterop on Linux); it reads
 * [leafCertDer] non-destructively.
 */
internal fun matchLeafHash(
    leafCertDer: ReadBuffer,
    hashes: List<CertificateHash>,
    bufferFactory: BufferFactory,
): LeafHashMatch {
    val digest = bufferFactory.allocate(SHA256_DIGEST_BYTES.bytes)
    return try {
        sha256Into(leafCertDer, digest)
        digest.resetForRead()
        val matched = hashes.any { it.value.contentEquals(digest) }
        LeafHashMatch(matched, "sha-256:" + digest.toHexString())
    } finally {
        digest.freeNativeMemory()
    }
}
