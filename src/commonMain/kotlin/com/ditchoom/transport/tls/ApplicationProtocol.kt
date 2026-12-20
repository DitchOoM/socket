package com.ditchoom.transport.tls

import com.ditchoom.outcome.Value
import com.ditchoom.transport.InternalSocketApi

/**
 * An application protocol a TLS or QUIC handshake negotiates (RFC 7301 ALPN), such as [Http2] or [Http1].
 *
 * [name] goes on the wire as its UTF-8 octets, which must number 1 to 255; any other name throws
 * [InvalidApplicationProtocolException] at construction, so every value that exists can be offered.
 */
class ApplicationProtocol(
    val name: String,
) {
    init {
        invalidity(name)?.let { throw InvalidApplicationProtocolException(it) }
    }

    /** The number of octets [name] occupies on the wire. */
    val octets: Int get() = utf8Octets(name)

    override fun equals(other: Any?): Boolean = other is ApplicationProtocol && name == other.name

    override fun hashCode(): Int = name.hashCode()

    override fun toString(): String = name

    /**
     * [name]'s UTF-8 octets, each as the char of the same value: the form JSSE (ISO-8859-1 by default),
     * Conscrypt and Node's `alpnProtocol` give a name in. The same as [name] when it is ASCII.
     */
    @InternalSocketApi
    fun octetString(): String {
        if (name.all { it.code < 0x80 }) return name
        val octets = StringBuilder(this.octets)
        var i = 0
        while (i < name.length) {
            val cp =
                if (name[i].isHighSurrogate()) {
                    (((name[i].code - 0xD800) shl 10) or (name[i + 1].code - 0xDC00)) + 0x10000
                } else {
                    name[i].code
                }
            i += if (cp >= 0x10000) 2 else 1
            when {
                cp < 0x80 -> octets.append(cp.toChar())
                cp < 0x800 -> octets.append((0xC0 or (cp shr 6)).toChar()).append((0x80 or (cp and 0x3F)).toChar())
                cp < 0x10000 ->
                    octets
                        .append((0xE0 or (cp shr 12)).toChar())
                        .append((0x80 or ((cp shr 6) and 0x3F)).toChar())
                        .append((0x80 or (cp and 0x3F)).toChar())
                else ->
                    octets
                        .append((0xF0 or (cp shr 18)).toChar())
                        .append((0x80 or ((cp shr 12) and 0x3F)).toChar())
                        .append((0x80 or ((cp shr 6) and 0x3F)).toChar())
                        .append((0x80 or (cp and 0x3F)).toChar())
            }
        }
        return octets.toString()
    }

    companion object {
        /** HTTP/2 over TLS (RFC 9113 §3.2). */
        val Http2: ApplicationProtocol = ApplicationProtocol("h2")

        /** HTTP/1.1 (RFC 7301 §6); its ALPN name is "http/1.1". */
        val Http1: ApplicationProtocol = ApplicationProtocol("http/1.1")

        /** HTTP/3 over QUIC (RFC 9114 §3.1). */
        val Http3: ApplicationProtocol = ApplicationProtocol("h3")

        /** The most octets one name may occupy (RFC 7301 §3.1). */
        const val MAX_OCTETS: Int = 255

        /** The most octets a whole offer may occupy: its list's 16-bit length (RFC 7301 §3.1). */
        const val MAX_OFFER_OCTETS: Int = 0xFFFF

        /** [protocols], unless their encoded list (each name after one length octet) exceeds [MAX_OFFER_OCTETS]. */
        @InternalSocketApi
        fun checkedOffer(protocols: List<ApplicationProtocol>): List<ApplicationProtocol> {
            var total = 0
            for (protocol in protocols) total += 1 + protocol.octets
            if (total > MAX_OFFER_OCTETS) throw InvalidApplicationProtocolException(InvalidApplicationProtocol.OfferTooLong(total))
            return protocols
        }

        private fun invalidity(name: String): InvalidApplicationProtocol? {
            if (name.isEmpty()) return InvalidApplicationProtocol.Empty
            var i = 0
            while (i < name.length) {
                val c = name[i]
                if (c.isHighSurrogate()) {
                    if (i + 1 >= name.length || !name[i + 1].isLowSurrogate()) return InvalidApplicationProtocol.UnpairedSurrogate(i)
                    i += 2
                    continue
                }
                if (c.isLowSurrogate()) return InvalidApplicationProtocol.UnpairedSurrogate(i)
                i++
            }
            val octets = utf8Octets(name)
            return if (octets > MAX_OCTETS) InvalidApplicationProtocol.TooLong(octets) else null
        }

        /** UTF-8 octets of a string whose surrogates are paired. */
        private fun utf8Octets(name: String): Int {
            var octets = 0
            var i = 0
            while (i < name.length) {
                val c = name[i].code
                when {
                    c < 0x80 -> octets += 1
                    c < 0x800 -> octets += 2
                    name[i].isHighSurrogate() -> {
                        octets += 4
                        i++
                    }
                    else -> octets += 3
                }
                i++
            }
            return octets
        }
    }
}

/** Why a name or an offer cannot be an [ApplicationProtocol] (RFC 7301 §3.1). */
sealed interface InvalidApplicationProtocol {
    /** The name has no octets. */
    data object Empty : InvalidApplicationProtocol

    /** The name's UTF-8 encoding is [octets] long, more than [ApplicationProtocol.MAX_OCTETS]. */
    @Value
    class TooLong(
        val octets: Int,
    ) : InvalidApplicationProtocol

    /** The UTF-16 unit at [index] is half of a surrogate pair, which has no UTF-8 encoding. */
    @Value
    class UnpairedSurrogate(
        val index: Int,
    ) : InvalidApplicationProtocol

    /** The offer's encoded list is [octets] long, more than [ApplicationProtocol.MAX_OFFER_OCTETS]. */
    @Value
    class OfferTooLong(
        val octets: Int,
    ) : InvalidApplicationProtocol
}

/** An [ApplicationProtocol] or an offer of them refused for [reason]. */
class InvalidApplicationProtocolException(
    val reason: InvalidApplicationProtocol,
) : IllegalArgumentException(reason.toString())
