@file:MustUseReturnValues

package com.ditchoom.transport.tls

import com.ditchoom.buffer.BufferFactory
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
 * The SHA-256 of a public key (a certificate's SubjectPublicKeyInfo): the `pin-sha256` of RFC 7469. A renewed certificate with the same key has
 * the same pin. Read from text by [parse]; [toString] writes that text.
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
        /** Reads `sha256/` and the 44 characters of base64 that 32 bytes make, as [toString] writes them. */
        fun parse(text: String): Outcome<KeyPin, NotAKeyPin> {
            val pin = if (text.startsWith(PREFIX)) digestOf(text.substring(PREFIX.length)) else null
            // Another spelling of the same bytes would never equal the pin of a certificate, so only the one spelling is a pin.
            return if (pin != null && pin.toString() == text) Outcome.ok(pin) else Outcome.failed(NotAKeyPin(text.length))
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

        private const val PREFIX = "sha256/"
        private const val SHA256_BYTES = 32
        private const val BASE64_CHARS = 44
    }
}

/** A text of [length] characters that is no `sha256/` and 44 characters of base64 ([KeyPin.parse]). */
@Value
@OptIn(ProtocolAuthor::class)
class NotAKeyPin(
    val length: Int,
) : Failure {
    override val kind: FailureKind get() = FailureKind.wrongCall

    override fun toString(): String = "Failure/NotAKeyPin(length=$length)"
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
