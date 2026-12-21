@file:OptIn(InternalHttpApi::class, com.ditchoom.sansio.ExperimentalSansIoApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.http.ContentLength
import com.ditchoom.http.ContentLengthMismatch
import com.ditchoom.http.FieldNames
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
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
                val colon = target.indexOf(':')
                val schemeText = target.substring(0, colon).lowercase()
                encodeScheme(schemeText)
                val authorityStart = colon + 3
                var pathStart = target.indexOf('/', authorityStart)
                if (pathStart < 0) pathStart = target.length
                encoder.pseudo(HpackStatic.AUTHORITY, 0, target.substring(authorityStart, pathStart), true)
                val path = if (pathStart == target.length) "/" else target.substring(pathStart)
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

    // :authority from Host (§8.3.1): the request's own authority, when it has one.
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

internal fun fieldsBound(fields: Fields): Int {
    var n = 0
    for (i in 0 until fields.size) {
        n += 12 + fields.name(i).text.length
        n += fields.valueBytes(i) { _, from, to -> to - from }
    }
    return n
}

/** What a request's fields must not carry (RFC 9113 §8.2.2), and its Content-Length: -1 when it has none. */
internal fun checkRequest(fields: Fields): Long {
        var length = -1L
        for (i in 0 until fields.size) {
            when {
                fields.nameIs(i, FieldNames.Connection) ||
                    fields.nameIs(i, FieldNames.KeepAlive) ||
                    fields.nameIs(i, FieldNames.ProxyConnection) ||
                    fields.nameIs(i, FieldNames.TransferEncoding) ||
                    fields.nameIs(i, FieldNames.Upgrade) -> throw ConnectionSpecificField(fields.name(i))
                fields.nameIs(i, FieldNames.Te) ->
                    if (!fields.valueBytes(i) { b, from, to -> isTrailers(b, from, to) }) throw ConnectionSpecificField(fields.name(i))
                fields.nameIs(i, FieldNames.ContentLength) -> {
                    val one = fields.valueBytes(i) { b, from, to -> ContentLength.read(b, from, to).fold({ it }, { -1L }) }
                    if (one < 0 || (length >= 0 && one != length)) throw ContentLengthMismatch(length, one)
                    length = one
                }
            }
        }
        return length
    }

internal fun checkTrailers(fields: Fields) {
        for (i in 0 until fields.size) {
            if (fields.nameIs(i, FieldNames.Connection) ||
                fields.nameIs(i, FieldNames.TransferEncoding) ||
                fields.nameIs(i, FieldNames.Upgrade) ||
                fields.nameIs(i, FieldNames.KeepAlive) ||
                fields.nameIs(i, FieldNames.ProxyConnection)
            ) {
                throw ConnectionSpecificField(fields.name(i))
            }
        }
    }

private fun isTrailers(
            b: ReadBuffer,
            from: Int,
            to: Int,
        ): Boolean {
            val t = "trailers"
            if (to - from != t.length) return false
            for (i in t.indices) if ((b[from + i].toInt() or 0x20) != t[i].code) return false
            return true
        }
