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
import com.ditchoom.quic.trust.LeafPins
import com.ditchoom.quic.trust.QuicCertificateCheck
import com.ditchoom.quic.trust.ServerCertVerifier
import com.ditchoom.quic.trust.ServerRoots
import com.ditchoom.transport.InsecureTlsApi

/**
 * What a session's trust was settled by: the server's name and the certificate check of its first, full handshake. The one identity of a check:
 * [QuicSessionKey] compares it, and a [QuicSessionTicket] carries it, so a ticket is offered only where it is the same.
 *
 * It is a SHA-256 of the name, the kind of the check, its roots and its pins, the same on every platform and in every process, and of nothing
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
        /** The trust of a connection to the server whose identity is [identity], checked as [check] says. */
        @OptIn(InsecureTlsApi::class) // It reads what the application chose.
        fun of(
            identity: Host,
            check: QuicCertificateCheck,
        ): SessionTrust {
            val digest = CheckDigest()
            digest.text(identity.certificateHost)
            // The numbers are part of the serialized form of a ticket: a case keeps its own for good.
            val verifiers =
                when (check) {
                    is QuicCertificateCheck.Required -> {
                        digest.number(1)
                        digest.roots(check.roots)
                        digest.pins(check.pins)
                        check.verifiers
                    }
                    is QuicCertificateCheck.PinnedOnly -> {
                        digest.number(2)
                        digest.pins(check.pins)
                        check.verifiers
                    }
                    is QuicCertificateCheck.VerifiersOnly -> {
                        digest.number(3)
                        check.verifiers
                    }
                    QuicCertificateCheck.Skipped -> {
                        digest.number(4)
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

    fun roots(roots: ServerRoots) =
        when (roots) {
            ServerRoots.System -> number(1)
            is ServerRoots.Anchors -> {
                number(2)
                number(roots.certificates.size)
                roots.certificates.forEach(::text)
            }
        }

    fun pins(pins: LeafPins) =
        when (pins) {
            LeafPins.None -> number(0)
            is LeafPins.AnyOf -> {
                number(pins.hashes.size)
                pins.hashes.forEach { update(it.value) }
            }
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
