package com.ditchoom.http

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.sansio.FieldName

/**
 * The names of headers: RFC 9110 calls a header a field. Well-known field names, lower case as HTTP/2 and HTTP/3 send them; HTTP/1.1 compares names without case. The names of
 * the HPACK (RFC 7541) and QPACK (RFC 9204) static tables, plus the HTTP/1.1 connection fields and the WebSocket
 * handshake fields. A parser hands these instances out for a name it knows, so a known name costs no allocation.
 */
@ExperimentalHttpApi
public object FieldNames {
    public val Accept: FieldName = FieldName("accept")
    public val AcceptCharset: FieldName = FieldName("accept-charset")
    public val AcceptEncoding: FieldName = FieldName("accept-encoding")
    public val AcceptLanguage: FieldName = FieldName("accept-language")
    public val AcceptRanges: FieldName = FieldName("accept-ranges")
    public val AccessControlAllowCredentials: FieldName = FieldName("access-control-allow-credentials")
    public val AccessControlAllowHeaders: FieldName = FieldName("access-control-allow-headers")
    public val AccessControlAllowMethods: FieldName = FieldName("access-control-allow-methods")
    public val AccessControlAllowOrigin: FieldName = FieldName("access-control-allow-origin")
    public val AccessControlExposeHeaders: FieldName = FieldName("access-control-expose-headers")
    public val AccessControlMaxAge: FieldName = FieldName("access-control-max-age")
    public val AccessControlRequestHeaders: FieldName = FieldName("access-control-request-headers")
    public val AccessControlRequestMethod: FieldName = FieldName("access-control-request-method")
    public val Age: FieldName = FieldName("age")
    public val Allow: FieldName = FieldName("allow")
    public val AltSvc: FieldName = FieldName("alt-svc")
    public val Authorization: FieldName = FieldName("authorization")
    public val CacheControl: FieldName = FieldName("cache-control")
    public val Connection: FieldName = FieldName("connection")
    public val ContentDisposition: FieldName = FieldName("content-disposition")
    public val ContentEncoding: FieldName = FieldName("content-encoding")
    public val ContentLanguage: FieldName = FieldName("content-language")
    public val ContentLength: FieldName = FieldName("content-length")
    public val ContentLocation: FieldName = FieldName("content-location")
    public val ContentRange: FieldName = FieldName("content-range")
    public val ContentSecurityPolicy: FieldName = FieldName("content-security-policy")
    public val ContentType: FieldName = FieldName("content-type")
    public val Cookie: FieldName = FieldName("cookie")
    public val Date: FieldName = FieldName("date")
    public val EarlyData: FieldName = FieldName("early-data")
    public val ETag: FieldName = FieldName("etag")
    public val Expect: FieldName = FieldName("expect")
    public val Expires: FieldName = FieldName("expires")
    public val Forwarded: FieldName = FieldName("forwarded")
    public val From: FieldName = FieldName("from")
    public val Host: FieldName = FieldName("host")
    public val IfMatch: FieldName = FieldName("if-match")
    public val IfModifiedSince: FieldName = FieldName("if-modified-since")
    public val IfNoneMatch: FieldName = FieldName("if-none-match")
    public val IfRange: FieldName = FieldName("if-range")
    public val IfUnmodifiedSince: FieldName = FieldName("if-unmodified-since")
    public val KeepAlive: FieldName = FieldName("keep-alive")
    public val LastEventId: FieldName = FieldName("last-event-id")
    public val LastModified: FieldName = FieldName("last-modified")
    public val Link: FieldName = FieldName("link")
    public val Location: FieldName = FieldName("location")
    public val MaxForwards: FieldName = FieldName("max-forwards")
    public val Origin: FieldName = FieldName("origin")
    public val Priority: FieldName = FieldName("priority")
    public val ProxyAuthenticate: FieldName = FieldName("proxy-authenticate")
    public val ProxyAuthorization: FieldName = FieldName("proxy-authorization")
    public val ProxyConnection: FieldName = FieldName("proxy-connection")
    public val Range: FieldName = FieldName("range")
    public val Referer: FieldName = FieldName("referer")
    public val Refresh: FieldName = FieldName("refresh")
    public val RetryAfter: FieldName = FieldName("retry-after")
    public val SecWebsocketAccept: FieldName = FieldName("sec-websocket-accept")
    public val SecWebsocketExtensions: FieldName = FieldName("sec-websocket-extensions")
    public val SecWebsocketKey: FieldName = FieldName("sec-websocket-key")
    public val SecWebsocketProtocol: FieldName = FieldName("sec-websocket-protocol")
    public val SecWebsocketVersion: FieldName = FieldName("sec-websocket-version")
    public val Server: FieldName = FieldName("server")
    public val SetCookie: FieldName = FieldName("set-cookie")
    public val StrictTransportSecurity: FieldName = FieldName("strict-transport-security")
    public val Te: FieldName = FieldName("te")
    public val TimingAllowOrigin: FieldName = FieldName("timing-allow-origin")
    public val Trailer: FieldName = FieldName("trailer")
    public val TransferEncoding: FieldName = FieldName("transfer-encoding")
    public val Upgrade: FieldName = FieldName("upgrade")
    public val UpgradeInsecureRequests: FieldName = FieldName("upgrade-insecure-requests")
    public val UserAgent: FieldName = FieldName("user-agent")
    public val Vary: FieldName = FieldName("vary")
    public val Via: FieldName = FieldName("via")
    public val WwwAuthenticate: FieldName = FieldName("www-authenticate")
    public val XContentTypeOptions: FieldName = FieldName("x-content-type-options")
    public val XForwardedFor: FieldName = FieldName("x-forwarded-for")
    public val XFrameOptions: FieldName = FieldName("x-frame-options")

    /**
     * The name of [text], validated: the well-known instance when there is one, else a new name in lower case.
     *
     * @throws InvalidSyntax when [text] is not a token.
     */
    public fun of(text: String): FieldName {
        if (!Syntax.isToken(text)) throw InvalidSyntax(SyntaxKind.FieldName, firstNonToken(text))
        val id = idOf(text)
        return if (id >= 0) wellKnown[id] else FieldName(text.lowercase())
    }

    // Every name above, by id. The id is an index here only; the static-table ids arrive with HTTP/2.
    private val wellKnown: Array<FieldName> =
        arrayOf(
            Accept,
            AcceptCharset,
            AcceptEncoding,
            AcceptLanguage,
            AcceptRanges,
            AccessControlAllowCredentials,
            AccessControlAllowHeaders,
            AccessControlAllowMethods,
            AccessControlAllowOrigin,
            AccessControlExposeHeaders,
            AccessControlMaxAge,
            AccessControlRequestHeaders,
            AccessControlRequestMethod,
            Age,
            Allow,
            AltSvc,
            Authorization,
            CacheControl,
            Connection,
            ContentDisposition,
            ContentEncoding,
            ContentLanguage,
            ContentLength,
            ContentLocation,
            ContentRange,
            ContentSecurityPolicy,
            ContentType,
            Cookie,
            Date,
            EarlyData,
            ETag,
            Expect,
            Expires,
            Forwarded,
            From,
            Host,
            IfMatch,
            IfModifiedSince,
            IfNoneMatch,
            IfRange,
            IfUnmodifiedSince,
            KeepAlive,
            LastEventId,
            LastModified,
            Link,
            Location,
            MaxForwards,
            Origin,
            Priority,
            ProxyAuthenticate,
            ProxyAuthorization,
            ProxyConnection,
            Range,
            Referer,
            Refresh,
            RetryAfter,
            SecWebsocketAccept,
            SecWebsocketExtensions,
            SecWebsocketKey,
            SecWebsocketProtocol,
            SecWebsocketVersion,
            Server,
            SetCookie,
            StrictTransportSecurity,
            Te,
            TimingAllowOrigin,
            Trailer,
            TransferEncoding,
            Upgrade,
            UpgradeInsecureRequests,
            UserAgent,
            Vary,
            Via,
            WwwAuthenticate,
            XContentTypeOptions,
            XForwardedFor,
            XFrameOptions,
        )

    // Open addressing over a power-of-two table; a slot holds id + 1, 0 is empty. Built once.
    private const val SLOTS: Int = 512
    private val slots: IntArray =
        IntArray(SLOTS).also { table ->
            for (id in wellKnown.indices) {
                val text = wellKnown[id].text
                var h = 0
                for (c in text) h = h * 31 + c.code
                var slot = mix(h)
                while (table[slot] != 0) slot = (slot + 1) and (SLOTS - 1)
                table[slot] = id + 1
            }
        }

    private fun mix(h: Int): Int = (h xor (h ushr 9) xor (h ushr 18)) and (SLOTS - 1)

    /** How many well-known names there are; ids are `0 until count`. */
    @InternalHttpApi
    public val count: Int get() = wellKnown.size

    /** The well-known name with [id]. */
    @InternalHttpApi
    public fun byId(id: Int): FieldName = wellKnown[id]

    /**
     * The id of the name in [buffer] at `[from, to)`, compared without case, or -1 when it is not well known. Reads by
     * index; the position is not moved; allocates nothing.
     */
    @InternalHttpApi
    public fun idOf(
        buffer: ReadBuffer,
        from: Int,
        to: Int,
    ): Int {
        var h = 0
        for (i in from until to) h = h * 31 + Syntax.lower(buffer[i].toInt() and 0xFF)
        var slot = mix(h)
        while (true) {
            val entry = slots[slot]
            if (entry == 0) return -1
            val text = wellKnown[entry - 1].text
            if (text.length == to - from && sameIgnoringCase(text, buffer, from)) return entry - 1
            slot = (slot + 1) and (SLOTS - 1)
        }
    }

    /** The id of [name] when it is well known (compared without case), or -1. */
    @InternalHttpApi
    public fun idOf(name: FieldName): Int = idOf(name.text)

    private fun idOf(text: String): Int {
        var h = 0
        for (c in text) h = h * 31 + Syntax.lower(c.code)
        var slot = mix(h)
        while (true) {
            val entry = slots[slot]
            if (entry == 0) return -1
            val known = wellKnown[entry - 1].text
            if (known.equals(text, ignoreCase = true)) return entry - 1
            slot = (slot + 1) and (SLOTS - 1)
        }
    }

    private fun sameIgnoringCase(
        text: String,
        buffer: ReadBuffer,
        from: Int,
    ): Boolean {
        for (i in text.indices) if (Syntax.lower(buffer[from + i].toInt() and 0xFF) != text[i].code) return false
        return true
    }
}
