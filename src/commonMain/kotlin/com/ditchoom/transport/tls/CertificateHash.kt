@file:MustUseReturnValues

package com.ditchoom.transport.tls

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi

/**
 * The SHA-256 of a server's own certificate (its DER), by which a client accepts exactly that certificate: the `serverCertificateHashes` of
 * W3C WebTransport ([CertificateCheck.ShortLivedCertificate]). Made by [sha256].
 *
 * It names the certificate itself, not an authority that signed it ([TrustedRoots] do that), and not a key ([KeyPin]), so it can vouch for a self-signed or
 * short-lived certificate with no authority at all.
 */
class CertificateHash
    @InternalSocketApi
    constructor(
        /** The 32 bytes of the hash, from its position to its limit. Reading a hash never moves them. */
        val value: ReadBuffer,
    ) {
        override fun equals(other: Any?): Boolean = this === other || (other is CertificateHash && value.contentEquals(other.value))

        override fun hashCode(): Int {
            var result = 1
            // per-byte: 32 bytes, for a hash table
            for (i in value.position() until value.limit()) result = 31 * result + value[i].toInt()
            return result
        }

        override fun toString(): String =
            buildString {
                append("CertificateHash(")
                for (i in value.position() until value.limit()) append(value[i].toUByte().toString(16).padStart(2, '0'))
                append(')')
            }

        @OptIn(InternalSocketApi::class)
        companion object {
            /** The hash whose bytes are what [digest] holds from its position to its limit, or [NotACertificateHash] when those are not 32. */
            fun sha256(digest: ReadBuffer): Outcome<CertificateHash, NotACertificateHash> =
                if (digest.remaining() == SHA256_BYTES) {
                    Outcome.ok(CertificateHash(digest))
                } else {
                    Outcome.failed(NotACertificateHash(digest.remaining().bytes))
                }

            private const val SHA256_BYTES = 32
        }
    }

/** A buffer of [size] where the 32 bytes of a SHA-256 were needed ([CertificateHash.sha256]). */
@Value
@OptIn(ProtocolAuthor::class)
class NotACertificateHash(
    val size: ByteCount,
) : Failure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/NotACertificateHash(size=$size)"
}
