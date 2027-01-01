@file:MustUseReturnValues

package com.ditchoom.transport.tls

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.decodeBase64Into
import com.ditchoom.buffer.encodeBase64Into
import com.ditchoom.buffer.managed
import com.ditchoom.outcome.Failure
import com.ditchoom.outcome.FailureKind
import com.ditchoom.outcome.Outcome
import com.ditchoom.outcome.ProtocolAuthor
import com.ditchoom.outcome.Value
import com.ditchoom.outcome.orReturn
import com.ditchoom.transport.InternalSocketApi

/** Public keys, by hash. */
sealed interface KeyPins {
    /** No key is pinned. */
    data object None : KeyPins

    /** Any one of [pins], of which there is at least one. */
    @Value
    class AnyOf internal constructor(
        val pins: Set<KeyPin>,
    ) : KeyPins

    companion object {
        /** [first] or one of [more]: the key of today and that of tomorrow, so that a server can change its key. */
        fun of(
            first: KeyPin,
            vararg more: KeyPin,
        ): AnyOf = AnyOf(setOf(first, *more))
    }
}

/**
 * The SHA-256 of a public key (a certificate's SubjectPublicKeyInfo, the DER of the key with its algorithm): the `pin-sha256` of RFC 7469. A
 * renewed certificate with the same key has the same pin. Its text is `sha256/` and the 44 characters of base64 of the 32 bytes, as [toString]
 * writes it and [parse] reads it:
 *
 * ```text
 * sha256/iDwPRF5HbQ5ElRwKrfOigw3bF1WERznTQP9lYMkxreg=
 * ```
 *
 * The base64 of it is printed by
 * `openssl x509 -in server.pem -pubkey -noout | openssl pkey -pubin -outform DER | openssl dgst -sha256 -binary | openssl base64`
 * (put `sha256/` before it). Made from text by [parse], from the 32 bytes of the hash by [sha256], or from the certificate itself by
 * [ofCertificate], which does the hashing.
 */
class KeyPin private constructor(
    private val base64: String,
) {
    override fun equals(other: Any?): Boolean = this === other || (other is KeyPin && base64 == other.base64)

    override fun hashCode(): Int = base64.hashCode()

    override fun toString(): String = PREFIX + base64

    /** The 32 bytes of the SHA-256. */
    @InternalSocketApi
    fun digest(): ReadBuffer = decodedBase64(base64)

    companion object {
        /**
         * Reads `sha256/` and the 44 characters of base64 that 32 bytes make, as [toString] writes them: only that one spelling, because another
         * spelling of the same bytes would never equal the pin of a certificate. What is no pin says what it looked like ([NotAKeyPin.Text]),
         * a bare base64 without the `sha256/` included.
         */
        fun parse(text: String): Outcome<KeyPin, NotAKeyPin> {
            val pin = if (text.startsWith(PREFIX)) digestOf(text.substring(PREFIX.length)) else null
            return if (pin != null &&
                pin.toString() == text
            ) {
                Outcome.ok(pin)
            } else {
                Outcome.failed(NotAKeyPin.Text(text.length, shapeOf(text)))
            }
        }

        /**
         * The pin whose hash is the 32 bytes [digest] holds from its position to its limit, when a pin comes as a digest (a file, a database,
         * a QR code of bytes). The position does not move. Not 32 bytes is [NotAKeyPin.Digest].
         */
        fun sha256(digest: ReadBuffer): Outcome<KeyPin, NotAKeyPin> =
            if (digest.remaining() ==
                SHA256_BYTES
            ) {
                Outcome.ok(ofDigest(digest))
            } else {
                Outcome.failed(NotAKeyPin.Digest(digest.remaining().bytes))
            }

        /**
         * The pin of the key of [certificate]: its DER, or its PEM (`BEGIN CERTIFICATE`; of several, the first, the server's own), read from its
         * position to its limit; the position does not move. What is hashed is the certificate's SubjectPublicKeyInfo, so a renewed certificate
         * of the same key has the same pin. The signature is not looked at: give it a certificate that you hold, not one that anybody sent.
         * Bytes that are neither are [NotAKeyPin.Certificate].
         */
        fun ofCertificate(certificate: ReadBuffer): Outcome<KeyPin, NotAKeyPin> {
            val der = derOf(certificate).orReturn { return Outcome.failed(it) }
            val key =
                publicKeysIn(listOf(der)).firstOrNull() ?: return Outcome.failed(NotAKeyPin.Certificate(certificate.remaining().bytes))
            return Outcome.ok(ofDigest(sha256Of(key)))
        }

        /** The pin of a SHA-256, whose 32 bytes [digest] holds from its position to its limit; the position does not move. */
        @InternalSocketApi
        fun ofDigest(digest: ReadBuffer): KeyPin {
            val from = digest.position()
            val text = BufferFactory.managed().allocate(BASE64_CHARS.bytes)
            digest.encodeBase64Into(text).let { }
            digest.position(from)
            text.resetForRead()
            return KeyPin(buildString(BASE64_CHARS) { while (text.hasRemaining()) append(text.readByte().toInt().toChar()) })
        }

        @OptIn(InternalSocketApi::class)
        private fun digestOf(base64: String): KeyPin? {
            if (base64.length != BASE64_CHARS || !base64.isBase64()) return null
            val bytes = decodedBase64(base64)
            return if (bytes.remaining() == SHA256_BYTES) ofDigest(bytes) else null
        }

        /** What a text that is no pin was. */
        private fun shapeOf(text: String): PinTextShape {
            val trimmed = text.trim()
            return when {
                trimmed.startsWith("-----BEGIN") -> PinTextShape.Pem
                trimmed.startsWith(PREFIX) ->
                    if (trimmed.length - PREFIX.length == BASE64_CHARS &&
                        trimmed.drop(PREFIX.length).isBase64()
                    ) {
                        PinTextShape.OtherSpelling
                    } else {
                        PinTextShape.WrongLength
                    }
                trimmed.length == BASE64_CHARS && trimmed.isBase64() -> PinTextShape.BareBase64
                trimmed.length == SHA256_BYTES * 2 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } -> PinTextShape.Hex
                trimmed.substringBefore('/', "").let {
                    it.isNotEmpty() &&
                        it.all { c ->
                            c.isLetterOrDigit()
                        }
                } -> PinTextShape.OtherAlgorithm
                else -> PinTextShape.Unknown
            }
        }

        private const val PREFIX = "sha256/"
        private const val SHA256_BYTES = 32
        private const val BASE64_CHARS = 44
    }
}

/** What a text that [KeyPin.parse] refused looked like, so that the failure can say what to change. */
enum class PinTextShape {
    /** The 44 characters of base64 of 32 bytes with no `sha256/` before them: the form most tools print. Put `sha256/` before it. */
    BareBase64,

    /** 64 hexadecimal digits: the hash, not written as a pin. Give the 32 bytes to [KeyPin.sha256], or write the pin in base64. */
    Hex,

    /** A PEM block. Give the certificate's bytes to [KeyPin.ofCertificate]: it hashes its key. */
    Pem,

    /** `sha256/` and base64 of 44 characters that is not the canonical spelling of 32 bytes (its last character has bits that 32 bytes do not have). */
    OtherSpelling,

    /** `sha256/`, and a number of characters other than 44. */
    WrongLength,

    /** A name, a slash and more, of another hash (`sha1/...`): only SHA-256 is read. */
    OtherAlgorithm,

    /** Nothing that this library knows. */
    Unknown,
}

/**
 * What was given where a [KeyPin] was wanted, and why it is none ([KeyPin.parse], [KeyPin.sha256], [KeyPin.ofCertificate]). Each case says what
 * it got; [wants] says what would do.
 */
@OptIn(ProtocolAuthor::class)
sealed interface NotAKeyPin : Failure {
    /** The form that a pin has, in words. */
    val wants: String get() = PIN_FORM

    override val kind: FailureKind get() = FailureKind.wrongCall

    /** A text of [length] characters that [looksLike] something else than `sha256/` and the 44 characters of base64 of 32 bytes. */
    @Value
    class Text(
        val length: Int,
        val looksLike: PinTextShape,
    ) : NotAKeyPin {
        override fun toString(): String = "Failure/NotAKeyPin/Text(length=$length, looksLike=$looksLike, wants=$wants)"
    }

    /** A digest of [size] where 32 bytes were wanted. */
    @Value
    class Digest(
        val size: ByteCount,
    ) : NotAKeyPin {
        override fun toString(): String = "Failure/NotAKeyPin/Digest(size=$size, wants=32 bytes: the SHA-256)"
    }

    /** [size] bytes that are neither the DER of a certificate nor a PEM block `BEGIN CERTIFICATE`. */
    @Value
    class Certificate(
        val size: ByteCount,
    ) : NotAKeyPin {
        override fun toString(): String = "Failure/NotAKeyPin/Certificate(size=$size, wants=a certificate, DER or PEM)"
    }
}

private const val PIN_FORM = "sha256/ and the 44 characters of base64 of the 32-byte SHA-256 of the public key (SubjectPublicKeyInfo)"

/** The DER of the first certificate in [certificate] (its own bytes, or the first `BEGIN CERTIFICATE` block of a PEM text), or why there is none. */
private fun derOf(certificate: ReadBuffer): Outcome<ReadBuffer, NotAKeyPin> {
    val none = Outcome.failed(NotAKeyPin.Certificate(certificate.remaining().bytes))
    if (!certificate.hasRemaining()) return none
    var first = certificate.position()
    // per-byte: the white space before a PEM text, a few bytes, once for each pin
    while (first < certificate.limit() && certificate[first].toInt().toChar().isWhitespace()) first++
    val pem = "-----BEGIN"
    val isPem = first + pem.length <= certificate.limit() && pem.indices.all { certificate[first + it].toInt() == pem[it].code }
    if (!isPem) return Outcome.ok(certificate.slice())
    // per-byte: a PEM text read as characters, once for each pin
    val text =
        buildString(certificate.limit() - first) {
            // per-byte: a PEM text read as characters, once for each pin
            for (i in first until certificate.limit()) append((certificate[i].toInt() and 0xFF).toChar())
        }
    val begin = "-----BEGIN CERTIFICATE-----"
    val at = text.indexOf(begin)
    if (at < 0) return none
    val inside = text.substring(at + begin.length).substringBefore("-----END CERTIFICATE-----", missingDelimiterValue = "")
    val body = inside.filterNot { it.isWhitespace() }
    return if (body.isBase64()) Outcome.ok(decodedBase64(body)) else none
}

/** Whether this is base64 of whole groups of four, with its padding: what [decodedBase64] takes. */
internal fun String.isBase64(): Boolean {
    val data = trimEnd('=')
    return isNotEmpty() &&
        length % 4 == 0 &&
        length - data.length <= 2 &&
        data.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '+' || it == '/' }
}

/** The bytes of [base64], a text [isBase64] took, ready to be read. */
internal fun decodedBase64(base64: String): ReadBuffer {
    val text = BufferFactory.managed().allocate(base64.length.bytes)
    base64.forEach { text.writeByte(it.code.toByte()).let { } }
    text.resetForRead()
    val out = BufferFactory.managed().allocate((base64.length / 4 * 3).bytes)
    text.decodeBase64Into(out).let { }
    out.resetForRead()
    return out
}
