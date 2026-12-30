package com.ditchoom.quic

import com.ditchoom.transport.tls.ApplicationProtocol

/**
 * The application protocols a QUIC connect or bind offers (RFC 9001 §8.1: QUIC always negotiates one), most preferred
 * first. Never empty, so no QUIC endpoint without ALPN can be written.
 *
 * ```kotlin
 * connectQuic(Quiche, Dial("example.com", 443), Alpn("myproto")) { openStream { write { writeText("hi") } } }
 * connectQuic(Quiche, Dial("example.com", 443), Alpn(ApplicationProtocol("h3"))) { openStream { write { writeText("hi") } } }
 * ```
 */
class Alpn private constructor(
    val protocols: List<ApplicationProtocol>,
) {
    /** [first], then [more], by name; a name that cannot go on the wire throws [com.ditchoom.transport.tls.InvalidApplicationProtocolException]. */
    constructor(first: String, vararg more: String) : this(listOf(ApplicationProtocol(first)) + more.map(::ApplicationProtocol))

    /** [first], then [more]. */
    constructor(first: ApplicationProtocol, more: List<ApplicationProtocol> = emptyList()) : this(listOf(first) + more)

    override fun equals(other: Any?): Boolean = other is Alpn && protocols == other.protocols

    override fun hashCode(): Int = protocols.hashCode()

    override fun toString(): String = "Alpn(${protocols.joinToString()})"
}
