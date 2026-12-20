package com.ditchoom.http

import kotlin.jvm.JvmInline

/**
 * A protocol a connection may switch to, as RFC 9110 §7.8 names it: `protocol-name ["/" protocol-version]`, each a token
 * (`websocket`, `h2c`, `TLS/1.3`). HTTP/1.1 sends it in an `Upgrade` field; HTTP/2 sends it as the `:protocol` pseudo-header
 * of an extended CONNECT (RFC 8441 §4).
 *
 * @throws InvalidSyntax when [text] is not one token, or two joined by a single `/`.
 */
@ExperimentalHttpApi
@JvmInline
public value class ProtocolName(
    public val text: String,
) {
    init {
        val bad = firstNonProtocolOctet(text)
        if (bad >= 0) throw InvalidSyntax(SyntaxKind.Protocol, bad)
    }

    override fun toString(): String = text

    public companion object {
        /** `websocket` (RFC 6455, RFC 8441). */
        public val WebSocket: ProtocolName = ProtocolName("websocket")
    }
}

private fun firstNonProtocolOctet(text: String): Int {
    if (text.isEmpty()) return 0
    var slash = -1
    for (i in text.indices) {
        val c = text[i].code
        if (c == '/'.code) {
            // One slash, with a token before and after it.
            if (slash >= 0 || i == 0 || i == text.length - 1) return i
            slash = i
        } else if (!Syntax.isTchar(c)) {
            return i
        }
    }
    return -1
}
