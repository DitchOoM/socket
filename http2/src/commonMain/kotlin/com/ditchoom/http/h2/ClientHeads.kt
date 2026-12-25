@file:OptIn(InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.http.AbsoluteTarget
import com.ditchoom.http.BodyBound
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.FieldNames
import com.ditchoom.http.FieldRules
import com.ditchoom.http.FieldVerdict
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.RequestAuthority
import com.ditchoom.http.RequestHead
import com.ditchoom.http.Scheme
import com.ditchoom.http.TargetForm
import com.ditchoom.http.nameIs
import com.ditchoom.http.valueBytes
import com.ditchoom.sansio.Fields

private const val PROTOCOL_PSEUDO = ":protocol"

/** A request's head as HPACK pseudo-fields and fields (RFC 9113 §8.3.1, RFC 8441 §4), written into [encoder]'s block. */
internal class ClientHeads(
    private val encoder: HpackEncoder,
    /** `:scheme` for an origin-form target: [Scheme.Https] over TLS, [Scheme.Http] over cleartext. */
    private val scheme: Scheme,
) {
    fun encodeRequest(request: RequestHead) {
        val method = request.method
        when (method) {
            Method.Get -> encoder.pseudo(HpackStatic.METHOD, HpackStatic.METHOD_GET, "", false)
            Method.Post -> encoder.pseudo(HpackStatic.METHOD, HpackStatic.METHOD_POST, "", false)
            else -> encoder.pseudo(HpackStatic.METHOD, 0, method.token, true)
        }
        val target = request.target.text
        when (request.targetForm) {
            TargetForm.Absolute -> {
                val parts = AbsoluteTarget.of(request.method, request.target)
                encodeScheme(parts.scheme.text)
                when (val authority = parts.authority) {
                    is RequestAuthority.Named -> encoder.pseudo(HpackStatic.AUTHORITY, 0, authority.authority.text, true)
                    RequestAuthority.Unnamed -> Unit
                }
                val path = parts.path.text
                encoder.pseudo(HpackStatic.PATH, if (path == "/") HpackStatic.PATH_ROOT else 0, path, false)
            }
            else -> {
                encodeScheme(scheme.text)
                encodeAuthority(request.fields)
                encoder.pseudo(HpackStatic.PATH, if (target == "/") HpackStatic.PATH_ROOT else 0, target, false)
            }
        }
        val fields = request.fields
        for (i in 0 until fields.size) {
            if (fields.nameIs(i, FieldNames.Host)) continue
            encoder.field(fields, i)
        }
    }

    // RFC 8441 §4: :method CONNECT, :protocol, :scheme, :path and :authority, then the fields. No Host: :authority is the authority.
    fun encodeExtended(connect: ExtendedConnect) {
        encoder.pseudo(HpackStatic.METHOD, 0, Method.Connect.token, true)
        encoder.pseudoNamed(PROTOCOL_PSEUDO, connect.protocol.text)
        encodeScheme(connect.scheme.text)
        val path = connect.path.text
        encoder.pseudo(HpackStatic.PATH, if (path == "/") HpackStatic.PATH_ROOT else 0, path, false)
        encoder.pseudo(HpackStatic.AUTHORITY, 0, connect.authority.text, true)
        val fields = connect.fields
        for (i in 0 until fields.size) {
            if (fields.nameIs(i, FieldNames.Host)) continue
            encoder.field(fields, i)
        }
    }

    private fun encodeScheme(text: String) {
        when (text) {
            "https" -> encoder.pseudo(HpackStatic.SCHEME, HpackStatic.SCHEME_HTTPS, text, false)
            "http" -> encoder.pseudo(HpackStatic.SCHEME, HpackStatic.SCHEME_HTTP, text, false)
            else -> encoder.pseudo(HpackStatic.SCHEME, 0, text, false)
        }
    }

    // :authority from Host (§8.3.1): the request's own authority, when it has one, held to the rules when it was given (AuthorityRules.checkSent).
    private fun encodeAuthority(fields: Fields) {
        for (i in 0 until fields.size) {
            if (!fields.nameIs(i, FieldNames.Host)) continue
            encoder.pseudoValue(HpackStatic.AUTHORITY, fields, i)
            return
        }
    }
}

// An upper bound on the HPACK block of a request: every string raw, every integer at its longest.
internal fun extendedBound(connect: ExtendedConnect): Int =
    96 + connect.protocol.text.length + connect.path.text.length + connect.authority.text.length + fieldsBound(connect.fields)

internal fun requestBound(request: RequestHead): Int =
    64 + request.method.token.length + request.target.text.length + fieldsBound(request.fields)

// The size of a request's list by RFC 9113 section 6.5.2 (each field's name and value and 32), as the peer counts it: the pseudo-fields and
// the fields exactly as encodeRequest writes them (no Host, :authority from it or from an absolute target).
internal fun requestList(
    request: RequestHead,
    scheme: Scheme,
): Long {
    val target = request.target.text
    var n = pseudoList(7, request.method.token.length)
    val fields = request.fields
    when (request.targetForm) {
        TargetForm.Absolute -> {
            val parts = AbsoluteTarget.of(request.method, request.target)
            n += pseudoList(7, parts.scheme.text.length)
            when (val authority = parts.authority) {
                is RequestAuthority.Named -> n += pseudoList(10, authority.authority.text.length)
                RequestAuthority.Unnamed -> Unit
            }
            n += pseudoList(5, parts.path.text.length)
        }
        else -> {
            n += pseudoList(7, scheme.text.length)
            n += pseudoList(5, target.length)
            return n + fieldsList(fields, HostField.AsAuthority)
        }
    }
    return n + fieldsList(fields, HostField.Dropped)
}

internal fun extendedList(connect: ExtendedConnect): Long =
    pseudoList(7, Method.Connect.token.length) +
        pseudoList(9, connect.protocol.text.length) +
        pseudoList(7, connect.scheme.text.length) +
        pseudoList(5, connect.path.text.length) +
        pseudoList(10, connect.authority.text.length) +
        fieldsList(connect.fields, HostField.Dropped)

private fun pseudoList(
    name: Int,
    value: Int,
): Long = 32L + name + value

/** How a Host field counts in a list: as a field, as the `:authority` the first one becomes (the others are dropped), or not at all. */
internal enum class HostField { Counted, AsAuthority, Dropped }

internal fun fieldsList(
    fields: Fields,
    host: HostField = HostField.Counted,
): Long {
    var n = 0L
    var authority = host == HostField.AsAuthority
    for (i in 0 until fields.size) {
        var nameLength = fields.name(i).text.length
        if (host != HostField.Counted && fields.nameIs(i, FieldNames.Host)) {
            if (!authority) continue
            authority = false
            nameLength = AUTHORITY_NAME
        }
        n += 32 + nameLength
        n += fields.valueBytes(i) { _, from, to -> to - from }
    }
    return n
}

private const val AUTHORITY_NAME = 10

internal fun fieldsBound(fields: Fields): Int {
    var n = 0
    for (i in 0 until fields.size) {
        n += 12 + fields.name(i).text.length
        n += fields.valueBytes(i) { _, from, to -> to - from }
    }
    return n
}

/** What a request's fields must not carry (RFC 9113 §8.2.2), and its Content-Length: [BodyBound.None] when it has none. */
internal fun checkRequest(fields: Fields): BodyBound {
    var bound = BodyBound.None
    for (i in 0 until fields.size) {
        if (FieldRules.checkConnectionSpecific(fields, i) !== FieldVerdict.Accepted) throw ConnectionSpecificField(fields.name(i))
        if (fields.nameIs(i, FieldNames.ContentLength)) {
            val next = fields.valueBytes(i) { b, from, to -> bound.declare(b, from, to) }
            if (next.isInvalid) throw ContentLengthMismatch.Unreadable()
            bound = next
        }
    }
    return bound
}

internal fun checkTrailers(fields: Fields) {
    for (i in 0 until fields.size) {
        if (FieldRules.isConnectionSpecificName(fields.name(i))) throw ConnectionSpecificField(fields.name(i))
    }
}
