package com.ditchoom.http

import com.ditchoom.address.InternalAddressApi
import com.ditchoom.address.readAuthority
import kotlin.jvm.JvmInline

/**
 * The origin's `host[:port]` as every request's Host field carries it (RFC 9110 §7.2): a host [com.ditchoom.address.Host.parse] reads, an
 * IPv6 address in brackets, and a port [com.ditchoom.address.Port.parse] reads.
 *
 * @throws InvalidSyntax when [text] is none.
 */
@ExperimentalHttpApi
@JvmInline
public value class Authority(
    public val text: String,
) {
    init {
        @OptIn(InternalAddressApi::class)
        readAuthority(
            text.length,
            ends = { false },
        ) { text[it].code }.fold({ _, _, _ -> }, { throw InvalidSyntax(SyntaxKind.FieldValue, 0) })
    }

    override fun toString(): String = text
}
