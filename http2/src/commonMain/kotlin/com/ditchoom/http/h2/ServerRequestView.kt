@file:OptIn(com.ditchoom.buffer.InternalBufferApi::class, InternalHttpApi::class)

package com.ditchoom.http.h2

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.freeIfNeeded
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.Method
import com.ditchoom.http.NamedFields
import com.ditchoom.http.ProtocolName
import com.ditchoom.http.Pseudo
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.Scheme
import com.ditchoom.http.latin1Of
import com.ditchoom.http.viewOf

/** The request head the decoder last read, lent to [H2Requests.request] for the call (RFC 9113 §8.3.1). */
internal class ServerRequestView(
    private val decoder: HpackDecoder,
) : H2ReceivedRequest {
    private val arena: ReadBuffer get() = decoder.fields.arena

    override val method: Method
        get() {
            val from = decoder.pseudoStart(Pseudo.Method)
            val to = decoder.pseudoEnd(Pseudo.Method)
            for (known in Method.Registered) if (sameText(known.token, from, to)) return known
            return Method(latin1Of(arena, from, to))
        }

    override val kind: RequestKind
        get() =
            when {
                decoder.hasPseudo(Pseudo.Protocol) ->
                    RequestKind.ExtendedConnect(
                        ProtocolName(latin1Of(arena, decoder.pseudoStart(Pseudo.Protocol), decoder.pseudoEnd(Pseudo.Protocol))),
                        Scheme(latin1Of(arena, decoder.pseudoStart(Pseudo.Scheme), decoder.pseudoEnd(Pseudo.Scheme))),
                        RequestTarget(latin1Of(arena, decoder.pseudoStart(Pseudo.Path), decoder.pseudoEnd(Pseudo.Path))),
                    )
                sameText(Method.Connect.token, decoder.pseudoStart(Pseudo.Method), decoder.pseudoEnd(Pseudo.Method)) -> RequestKind.Connect
                else -> RequestKind.Plain
            }

    override fun schemeBytes(): ReadBuffer = pseudoView(Pseudo.Scheme)

    override fun pathBytes(): ReadBuffer = pseudoView(Pseudo.Path)

    override fun authorityBytes(): ReadBuffer {
        if (decoder.hasPseudo(Pseudo.Authority)) return pseudoView(Pseudo.Authority)
        val f = decoder.fields
        for (i in 0 until f.size) if (f.nameIs(i, FieldNames.Host)) return f.value(i)
        return ReadBuffer.EMPTY_BUFFER
    }

    override val fields: NamedFields get() = decoder.fields

    override fun toHead(factory: BufferFactory): RequestHead {
        val f = decoder.fields
        val list = FieldList(factory)
        var hasHost = false
        var crumbs = 0
        var crumbBytes = 0
        for (i in 0 until f.size) {
            when {
                f.nameIs(i, FieldNames.Cookie) -> {
                    crumbs++
                    crumbBytes += f.valueEnd(i) - f.valueStart(i)
                }
                else -> {
                    if (f.nameIs(i, FieldNames.Host)) hasHost = true
                    list.addBinary(f.name(i), f.value(i))
                }
            }
        }
        if (!hasHost && (decoder.hasPseudo(Pseudo.Authority))) list.addBinary(FieldNames.Host, pseudoView(Pseudo.Authority))
        if (crumbs > 0) joinCrumbs(list, factory, crumbs, crumbBytes)
        val tunnel = tunnelAuthority()
        val target =
            if (tunnel ==
                null
            ) {
                RequestTarget(latin1Of(arena, decoder.pseudoStart(Pseudo.Path), decoder.pseudoEnd(Pseudo.Path)))
            } else {
                RequestTarget(tunnel)
            }
        return RequestHead(method, target, HttpVersion.Http2, list)
    }

    // RFC 9113 §8.2.3: the crumbs of one Cookie field are joined with "; " in the order they came.
    private fun joinCrumbs(
        list: FieldList,
        factory: BufferFactory,
        crumbs: Int,
        crumbBytes: Int,
    ) {
        val f = decoder.fields
        val joined = factory.allocate((crumbBytes + 2 * (crumbs - 1)).coerceAtLeast(1).bytes)
        var first = true
        for (i in 0 until f.size) {
            if (!f.nameIs(i, FieldNames.Cookie)) continue
            if (!first) {
                joined.writeByte(';'.code.toByte())
                joined.writeByte(' '.code.toByte())
            }
            first = false
            val v = f.value(i)
            joined.write(v)
        }
        joined.resetForRead()
        list.addBinary(FieldNames.Cookie, joined)
        joined.freeIfNeeded()
    }

    /**
     * The authority-form target (`host:port`) of a CONNECT or an extended CONNECT, which is a CONNECT with its path beside it in [kind]
     * (RFC 8441 section 4); null for any other request. An extended CONNECT's `:authority` may carry no port (RFC 8441 examples do not): it
     * then takes its scheme's default, as RFC 3986 section 6.2.3 normalises it.
     */
    fun tunnelAuthority(): String? {
        val k = kind
        if (k === RequestKind.Plain) return null
        if (!decoder.hasPseudo(Pseudo.Authority)) return ""
        val text = latin1Of(arena, decoder.pseudoStart(Pseudo.Authority), decoder.pseudoEnd(Pseudo.Authority))
        if (k !is RequestKind.ExtendedConnect || hasPort(text)) return text
        return text + (if (k.scheme == Scheme.Http) ":80" else ":443")
    }

    private fun hasPort(authority: String): Boolean = authority.lastIndexOf(':') > authority.lastIndexOf(']')

    private fun pseudoView(pseudo: Pseudo): ReadBuffer =
        if (decoder.hasPseudo(pseudo)) viewOf(arena, decoder.pseudoStart(pseudo), decoder.pseudoEnd(pseudo)) else ReadBuffer.EMPTY_BUFFER

    private fun sameText(
        text: String,
        from: Int,
        to: Int,
    ): Boolean {
        if (to - from != text.length) return false
        val b = arena
        for (i in text.indices) if ((b[from + i].toInt() and 0xFF) != text[i].code) return false
        return true
    }

    override fun toString(): String = "H2ReceivedRequest($method, fields=${decoder.fields.size})"
}
