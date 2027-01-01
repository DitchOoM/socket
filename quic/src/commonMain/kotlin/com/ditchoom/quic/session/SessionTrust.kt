@file:Suppress("ktlint:standard:backing-property-naming") // `val _ =` drops an answer on purpose

package com.ditchoom.quic.session

import com.ditchoom.address.Host
import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.crypto.SHA256_DIGEST_BYTES
import com.ditchoom.buffer.crypto.Sha256Digest
import com.ditchoom.buffer.managed
import com.ditchoom.buffer.writeText
import com.ditchoom.quic.InternalQuicApi
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.tls.CertificateCheck
import com.ditchoom.transport.tls.CertificateHash
import com.ditchoom.transport.tls.HostnameCheck
import com.ditchoom.transport.tls.InsecureTlsApi
import com.ditchoom.transport.tls.KeyPins
import com.ditchoom.transport.tls.ServerCertVerifier
import com.ditchoom.transport.tls.TrustedRoots

/**
 * What a session's trust was settled by: the server's name and the certificate check of its first, full handshake. The one identity of a check:
 * [QuicSessionKey] compares it, and a [QuicSessionTicket] carries it, so a ticket is offered only where it is the same.
 *
 * It is a SHA-256 of the name, the kind of the check and each part of it, the same on every platform and in every process, and of nothing
 * that is secret. The app's own verifiers are code and have no such form: they are compared as they are, by [ServerCertVerifier]'s `equals`.
 */
@InternalQuicApi
class SessionTrust private constructor(
    // The 32 bytes as four longs: a value per ticket and connection, with no buffer to keep.
    private val a: Long,
    private val b: Long,
    private val c: Long,
    private val d: Long,
    private val verifiers: List<ServerCertVerifier>,
) {
    /** Whether [writeTo] says all of it: not when it has verifiers, which cannot be written. */
    internal val isWritable: Boolean get() = verifiers.isEmpty()

    /** The [BYTES] of the fingerprint. */
    internal fun writeTo(out: WriteBuffer) {
        out.writeLong(a)
        out.writeLong(b)
        out.writeLong(c)
        out.writeLong(d)
    }

    override fun equals(other: Any?): Boolean =
        other is SessionTrust && a == other.a && b == other.b && c == other.c && d == other.d && verifiers == other.verifiers

    override fun hashCode(): Int = a.hashCode() * 31 + verifiers.hashCode()

    override fun toString(): String = "SessionTrust(${a.toULong().toString(16)}, ${verifiers.size} verifiers)"

    companion object {
        /** The trust of a connection to the server whose identity is [identity], checked as [check] says, whose certificate is one of [beside] if there are any. */
        @OptIn(InsecureTlsApi::class) // It reads what the application chose.
        fun of(
            identity: Host,
            check: CertificateCheck,
            beside: List<CertificateHash>,
        ): SessionTrust {
            val digest = CheckDigest()
            digest.text(identity.certificateHost)
            digest.hashes(beside)
            // The numbers are part of the serialized form of a ticket: a case keeps its own for good. 1 to 4 were those of a check with other parts.
            val verifiers =
                when (check) {
                    is CertificateCheck.Required -> {
                        digest.number(5)
                        digest.roots(check.roots)
                        digest.hostname(check.hostname)
                        digest.keys(check.pins)
                        check.verifiers
                    }
                    is CertificateCheck.PinnedKey -> {
                        digest.number(6)
                        digest.keys(check.pins)
                        check.verifiers
                    }
                    is CertificateCheck.ShortLivedCertificate -> {
                        digest.number(7)
                        digest.hashes(check.hashes)
                        check.verifiers
                    }
                    is CertificateCheck.VerifiersOnly -> {
                        digest.number(8)
                        check.verifiers
                    }
                    CertificateCheck.Skipped -> {
                        digest.number(9)
                        emptyList()
                    }
                }
            return read(digest.bytes(), verifiers)
        }

        /** The trust without verifiers whose fingerprint the next [BYTES] of [from] are. */
        internal fun read(from: ReadBuffer): SessionTrust = read(from, emptyList())

        private fun read(
            from: ReadBuffer,
            verifiers: List<ServerCertVerifier>,
        ) = SessionTrust(from.readLong(), from.readLong(), from.readLong(), from.readLong(), verifiers)

        internal const val BYTES = SHA256_DIGEST_BYTES
    }
}

/** The parts of a check one after the other, each text with its length before it, so no two checks have the same bytes. */
private class CheckDigest {
    private val sha = Sha256Digest()

    fun number(value: Int) {
        val out = BufferFactory.managed().allocate(Int.SIZE_BYTES.bytes)
        out.writeInt(value)
        out.resetForRead()
        update(out)
    }

    fun text(value: String) {
        val out = BufferFactory.managed().allocate((value.length * MOST_UTF8_A_CHAR).bytes)
        out.writeText(value, Utf8.Lenient)
        out.resetForRead()
        number(out.remaining())
        update(out)
    }

    @OptIn(InternalSocketApi::class)
    fun roots(roots: TrustedRoots) =
        when (roots) {
            TrustedRoots.System -> number(1)
            is TrustedRoots.Only -> {
                number(2)
                texts(roots.certificates)
            }
            is TrustedRoots.SystemAnd -> {
                number(3)
                texts(roots.certificates)
            }
        }

    @OptIn(InsecureTlsApi::class) // It reads what the application chose.
    fun hostname(check: HostnameCheck) =
        when (check) {
            HostnameCheck.Required -> number(1)
            HostnameCheck.Skipped -> number(2)
        }

    /** The same for equal pins, whatever order they were named in. */
    fun keys(pins: KeyPins) =
        when (pins) {
            KeyPins.None -> number(0)
            is KeyPins.AnyOf -> texts(pins.pins.map { it.toString() }.sorted())
        }

    fun hashes(hashes: List<CertificateHash>) {
        number(hashes.size)
        hashes.forEach { update(it.value) }
    }

    private fun texts(values: List<String>) {
        number(values.size)
        values.forEach(::text)
    }

    fun bytes(): ReadBuffer {
        val out = BufferFactory.managed().allocate(SHA256_DIGEST_BYTES.bytes)
        sha.digestInto(out)
        out.resetForRead()
        return out
    }

    private fun update(input: ReadBuffer) {
        val _ = sha.update(input) // answers itself, to chain
    }

    private companion object {
        const val MOST_UTF8_A_CHAR = 3
    }
}
