package com.ditchoom.socket.quic.trust

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.quic.QuicOptions

/**
 * A pinned server **leaf**-certificate hash for `serverCertificateHashes`-style verification (W3C
 * WebTransport): the peer's TLS leaf certificate is accepted iff the hash of its DER encoding equals one
 * of the pinned values.
 *
 * Distinct from [QuicOptions.trustedCaCertificatesPem], which pins *CA anchors* and still walks a chain.
 * This pins the *leaf itself*, so it can authenticate a self-signed or short-lived certificate with no
 * CA at all — see [QuicOptions.certificateHashVerification] for how it combines with chain validation.
 *
 * @property value the raw hash bytes. For `"sha-256"` this is exactly 32 bytes; the buffer is read from
 *   its current [ReadBuffer.position] to its limit at verification time and is not consumed.
 * @property algorithm the hash algorithm. Only `"sha-256"` is defined by the WebTransport spec and
 *   currently supported.
 */
class CertificateHash(
    val value: ReadBuffer,
    val algorithm: String = "sha-256",
) {
    init {
        require(algorithm == "sha-256") {
            "Unsupported certificate hash algorithm '$algorithm' (only \"sha-256\")"
        }
        require(value.remaining() == SHA256_BYTES) {
            "sha-256 certificate hash must be $SHA256_BYTES bytes, got ${value.remaining()}"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CertificateHash) return false
        return algorithm == other.algorithm && value.contentEquals(other.value)
    }

    override fun hashCode(): Int {
        // Content-based, consistent with equals (ReadBuffer has no contentHashCode). Positional reads
        // (get(index)) over the remaining bytes — does not consume the buffer. Cheap for a 32-byte hash.
        var result = algorithm.hashCode()
        val end = value.position() + value.remaining()
        var i = value.position()
        while (i < end) {
            result = 31 * result + value[i].toInt()
            i++
        }
        return result
    }

    override fun toString(): String = "CertificateHash($algorithm, ${value.remaining()}B)"

    private companion object {
        const val SHA256_BYTES = 32
    }
}
