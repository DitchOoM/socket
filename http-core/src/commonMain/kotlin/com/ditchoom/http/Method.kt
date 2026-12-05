package com.ditchoom.http

import kotlin.jvm.JvmInline

/**
 * A request method (RFC 9110 §9), case-sensitive. An open set: the IANA registry grows, so any token is a method and the
 * registered ones are constants. Equal when the tokens are equal.
 *
 * @throws InvalidSyntax when [token] is not a token.
 */
@ExperimentalHttpApi
@JvmInline
public value class Method(
    public val token: String,
) {
    init {
        if (!Syntax.isToken(token)) throw InvalidSyntax(SyntaxKind.Method, firstNonToken(token))
    }

    /** Safe (RFC 9110 §9.2.1): the client asks for nothing to change. GET, HEAD, OPTIONS, TRACE. */
    public val isSafe: Boolean get() = this == Get || this == Head || this == Options || this == Trace

    /**
     * Idempotent (RFC 9110 §9.2.2): sending it twice means what sending it once does, so a client may repeat it after a
     * connection failed before the response. The safe methods, PUT and DELETE.
     */
    public val isIdempotent: Boolean get() = isSafe || this == Put || this == Delete

    override fun toString(): String = token

    public companion object {
        public val Get: Method = Method("GET")
        public val Head: Method = Method("HEAD")
        public val Post: Method = Method("POST")
        public val Put: Method = Method("PUT")
        public val Delete: Method = Method("DELETE")
        public val Connect: Method = Method("CONNECT")
        public val Options: Method = Method("OPTIONS")
        public val Trace: Method = Method("TRACE")

        /** RFC 5789. */
        public val Patch: Method = Method("PATCH")

        /** Every constant above, for parsers that intern a method without allocating. */
        @InternalHttpApi
        public val Registered: Array<Method> = arrayOf(Get, Head, Post, Put, Delete, Connect, Options, Trace, Patch)
    }
}

internal fun firstNonToken(text: CharSequence): Int {
    for (i in text.indices) if (!Syntax.isTchar(text[i].code)) return i
    return text.length
}
