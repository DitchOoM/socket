package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.QpackHeaderField
import com.ditchoom.outcome.Value

/** The application protocol a WebTransport session agreed through `WT-Available-Protocols` and `WT-Protocol`. */
sealed interface WebTransportSubprotocol {
    /** Nothing was negotiated. */
    data object None : WebTransportSubprotocol

    /** The server chose [name] from the client's offer. */
    @Value
    class Chosen(
        val name: String,
    ) : WebTransportSubprotocol
}

/** How a client reads a server's answer against what it offered. */
sealed interface WebTransportSubprotocolResolution {
    /** The answer is absent or ignorable ([WebTransportSubprotocol.None]), or names one of the offered protocols. */
    @Value
    class Agreed(
        val subprotocol: WebTransportSubprotocol,
    ) : WebTransportSubprotocolResolution

    /** The server answered [answered], which was not offered; the client closes the session with `WT_ALPN_ERROR`. */
    @Value
    class Mismatch(
        val answered: String,
    ) : WebTransportSubprotocolResolution
}

/** The result of writing a protocol list or choice as a Structured Field value. */
internal sealed interface SubprotocolEncoding {
    /** The header value to send. */
    data class Encoded(
        val value: String,
    ) : SubprotocolEncoding

    /** There was nothing to offer, so no header is sent. */
    data object NothingToOffer : SubprotocolEncoding

    /** [name] has a character a Structured Field String cannot carry (outside printable ASCII). */
    data class Unencodable(
        val name: String,
    ) : SubprotocolEncoding
}

/** What a `WT-Available-Protocols` header value held. */
internal sealed interface AvailableProtocols {
    /** A well-formed List of Strings, in preference order. */
    data class Offered(
        val names: List<String>,
    ) : AvailableProtocols

    /** Malformed or holding a non-String member: the whole field is ignored (draft-17 §3.3). */
    data object Ignored : AvailableProtocols
}

/** What a `WT-Protocol` header value held. */
internal sealed interface ProtocolChoice {
    /** A well-formed String Item. */
    data class Answered(
        val name: String,
    ) : ProtocolChoice

    /** Malformed or not a String: the field is ignored (draft-17 §3.3). */
    data object Ignored : ProtocolChoice
}

/**
 * `WT-Available-Protocols` (a List) and `WT-Protocol` (an Item) of draft-ietf-webtrans-http3-17 §3.3: Structured Fields
 * (RFC 9651) whose only valid member type is a String. Parameters are accepted and ignored.
 */
internal object WebTransportSubprotocols {
    const val AVAILABLE_PROTOCOLS_FIELD: String = "wt-available-protocols"
    const val PROTOCOL_FIELD: String = "wt-protocol"

    fun encodeAvailable(names: List<String>): SubprotocolEncoding {
        if (names.isEmpty()) return SubprotocolEncoding.NothingToOffer
        val parts = ArrayList<String>(names.size)
        for (name in names) parts += quote(name) ?: return SubprotocolEncoding.Unencodable(name)
        return SubprotocolEncoding.Encoded(parts.joinToString(", "))
    }

    fun encodeChosen(name: String): SubprotocolEncoding =
        quote(name)?.let { SubprotocolEncoding.Encoded(it) } ?: SubprotocolEncoding.Unencodable(name)

    fun parseAvailable(value: String): AvailableProtocols {
        val cursor = Cursor(value)
        cursor.skipSpaces()
        val names = ArrayList<String>()
        if (cursor.atEnd()) return AvailableProtocols.Offered(names)
        while (true) {
            names += cursor.member() ?: return AvailableProtocols.Ignored
            cursor.skipWhitespace()
            if (cursor.atEnd()) return AvailableProtocols.Offered(names)
            if (!cursor.take(',')) return AvailableProtocols.Ignored
            cursor.skipWhitespace()
            if (cursor.atEnd()) return AvailableProtocols.Ignored
        }
    }

    fun parseChoice(value: String): ProtocolChoice {
        val cursor = Cursor(value)
        cursor.skipSpaces()
        val name = cursor.member() ?: return ProtocolChoice.Ignored
        cursor.skipSpaces()
        return if (cursor.atEnd()) ProtocolChoice.Answered(name) else ProtocolChoice.Ignored
    }

    /** Reads the server's answer in [responseHeaders] against the [offered] list a client sent. */
    fun resolve(
        offered: List<String>,
        responseHeaders: List<QpackHeaderField>,
    ): WebTransportSubprotocolResolution {
        val lines = responseHeaders.filter { it.name.equals(PROTOCOL_FIELD, ignoreCase = true) }
        if (lines.isEmpty()) return WebTransportSubprotocolResolution.Agreed(WebTransportSubprotocol.None)
        return when (val choice = parseChoice(lines.joinToString(", ") { it.value })) {
            ProtocolChoice.Ignored -> WebTransportSubprotocolResolution.Agreed(WebTransportSubprotocol.None)
            is ProtocolChoice.Answered ->
                if (choice.name in offered) {
                    WebTransportSubprotocolResolution.Agreed(WebTransportSubprotocol.Chosen(choice.name))
                } else {
                    WebTransportSubprotocolResolution.Mismatch(choice.name)
                }
        }
    }

    /** The offered list in [requestHeaders], or [AvailableProtocols.Offered] with no names when the field is absent. */
    fun offeredIn(requestHeaders: List<QpackHeaderField>): AvailableProtocols {
        val lines = requestHeaders.filter { it.name.equals(AVAILABLE_PROTOCOLS_FIELD, ignoreCase = true) }
        if (lines.isEmpty()) return AvailableProtocols.Offered(emptyList())
        return parseAvailable(lines.joinToString(", ") { it.value })
    }

    private fun quote(name: String): String? {
        val out = StringBuilder(name.length + 2).append('"')
        for (c in name) {
            if (c.code < 0x20 || c.code > 0x7e) return null
            if (c == '"' || c == '\\') out.append('\\')
            out.append(c)
        }
        return out.append('"').toString()
    }

    private class Cursor(
        private val text: String,
    ) {
        private var at = 0

        fun atEnd() = at >= text.length

        fun take(c: Char): Boolean = (at < text.length && text[at] == c).also { if (it) at++ }

        fun skipSpaces() {
            while (at < text.length && text[at] == ' ') at++
        }

        fun skipWhitespace() {
            while (at < text.length && (text[at] == ' ' || text[at] == '\t')) at++
        }

        /** One String member with its parameters skipped, or null when it is anything else or malformed. */
        fun member(): String? {
            val name = string() ?: return null
            while (take(';')) {
                skipSpaces()
                if (!key()) return null
                if (take('=') && !parameterValue()) return null
            }
            return name
        }

        private fun string(): String? {
            if (!take('"')) return null
            val out = StringBuilder()
            while (at < text.length) {
                val c = text[at++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        if (at >= text.length) return null
                        val escaped = text[at++]
                        if (escaped != '"' && escaped != '\\') return null
                        out.append(escaped)
                    }
                    c.code < 0x20 || c.code > 0x7e -> return null
                    else -> out.append(c)
                }
            }
            return null
        }

        private fun key(): Boolean {
            val first = text.getOrNull(at) ?: return false
            if (!(first in 'a'..'z' || first == '*')) return false
            at++
            while (at < text.length && (text[at] in 'a'..'z' || text[at] in '0'..'9' || text[at] in "_-.*")) at++
            return true
        }

        private fun parameterValue(): Boolean {
            if (text.getOrNull(at) == '"') return string() != null
            val start = at
            while (at < text.length && text[at] != ',' && text[at] != ';' && text[at] != ' ' && text[at] != '\t') at++
            return at > start
        }
    }
}
