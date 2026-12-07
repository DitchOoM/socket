package com.ditchoom.http

import kotlin.jvm.JvmInline

/**
 * The scheme of a request's target (RFC 3986 §3.1), lower case: what HTTP/2 and HTTP/3 send as `:scheme`. The
 * connection knows it (TLS or not); an absolute-form target names its own.
 *
 * @throws InvalidSyntax when [text] is not a letter followed by letters, digits, `+`, `-` or `.`.
 */
@ExperimentalHttpApi
@JvmInline
public value class Scheme(
    public val text: String,
) {
    init {
        val bad = firstNonSchemeChar(text)
        if (bad >= 0) throw InvalidSyntax(SyntaxKind.Scheme, bad)
    }

    override fun toString(): String = text

    public companion object {
        /** `http`: no TLS (h2c with prior knowledge, RFC 9113 §3.3). */
        public val Http: Scheme = Scheme("http")

        /** `https`: TLS. */
        public val Https: Scheme = Scheme("https")
    }
}

private fun firstNonSchemeChar(text: String): Int {
    if (text.isEmpty()) return 0
    for (i in text.indices) {
        val c = text[i].code
        val lower = c in 'a'.code..'z'.code
        val ok = lower || (i > 0 && (c in '0'.code..'9'.code || c == '+'.code || c == '-'.code || c == '.'.code))
        if (!ok) return i
    }
    return -1
}
