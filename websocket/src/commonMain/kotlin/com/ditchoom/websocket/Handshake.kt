package com.ditchoom.websocket

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.ByteOrder
import com.ditchoom.buffer.PlatformBuffer
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.writeText
import com.ditchoom.http.FieldList
import com.ditchoom.http.FieldNames
import com.ditchoom.http.HttpVersion
import com.ditchoom.http.Method
import com.ditchoom.http.RequestHead
import com.ditchoom.http.RequestTarget
import com.ditchoom.http.nameIs
import com.ditchoom.http.valueText
import com.ditchoom.sansio.Fields
import com.ditchoom.sansio.RandomSource
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/** RFC 6455 §4.2.2. */
private const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

/** A fresh `Sec-WebSocket-Key`: 16 random bytes, base64 (RFC 6455 §4.1). */
@OptIn(ExperimentalEncodingApi::class)
internal fun newWebSocketKey(random: RandomSource): String {
    @Suppress("NoByteArrayInProd") // kotlin.io.encoding.Base64 takes a ByteArray; 16 bytes once per upgrade
    val bytes = ByteArray(16)
    for (word in 0 until 4) {
        val bits = random.nextInt()
        for (i in 0 until 4) bytes[word * 4 + i] = (bits ushr (i * 8)).toByte()
    }
    return Base64.encode(bytes)
}

/** The `Sec-WebSocket-Accept` a server must answer [key] with (RFC 6455 §4.2.2); the hash is made in the memory in scope and given back. */
@OptIn(ExperimentalEncodingApi::class)
context(memory: BufferFactory)
internal fun acceptFor(key: String): String {
    val text = key + GUID
    val input = memory.allocate(text.length.bytes)
    val digest = memory.allocate(Sha1.DIGEST_SIZE.bytes)
    try {
        input.writeText(text, Utf8.Lenient)
        input.resetForRead()
        digest.writeSha1Of(input)
        digest.resetForRead()
        @Suppress("NoByteArrayInProd") // kotlin.io.encoding.Base64 takes a ByteArray; 20 bytes once per upgrade
        val bytes = digest.readByteArray(Sha1.DIGEST_SIZE)
        return Base64.encode(bytes)
    } finally {
        input.freeNativeMemory()
        digest.freeNativeMemory()
    }
}

/** The smallest LZ77 window this platform deflates with: 15 where zlib takes no window size (JVM), else 9. */
internal expect val narrowestWindow: Int

/** The upgrade request for [request], with [key] (RFC 6455 §4.1); its fields are kept in the memory in scope. */
context(memory: BufferFactory)
internal fun upgradeHead(
    request: WsRequest,
    key: String,
): RequestHead {
    val fields = FieldList(memory)
    fields.add(FieldNames.Host, request.host)
    fields.add(FieldNames.Upgrade, "websocket")
    fields.add(FieldNames.Connection, "Upgrade")
    fields.add(FieldNames.SecWebsocketKey, key)
    fields.add(FieldNames.SecWebsocketVersion, "13")
    if (request.subprotocols.isNotEmpty()) {
        fields.add(FieldNames.SecWebsocketProtocol, request.subprotocols.joinToString(", ") { it.text })
    }
    when (val c = request.compression) {
        WsCompression.Off -> Unit
        is PerMessageDeflate -> fields.add(FieldNames.SecWebsocketExtensions, deflateOffer(c))
    }
    for ((name, value) in request.fields) fields.add(name, value)
    return RequestHead(Method.Get, RequestTarget(request.path), HttpVersion.Http11, fields)
}

private fun deflateOffer(c: PerMessageDeflate): String {
    val offer = StringBuilder("permessage-deflate")
    if (c.client == Takeover.Reset) offer.append("; client_no_context_takeover")
    if (c.server == Takeover.Reset) offer.append("; server_no_context_takeover")
    // Always offered: a window narrower than this platform can deflate with means sending uncompressed.
    offer.append("; client_max_window_bits")
    return offer.toString()
}

/** What the 101 settled: the subprotocol picked, and how messages are compressed. */
internal class Negotiated(
    /** The subprotocol the server picked; empty when it picked none. */
    val subprotocol: String,
    val deflate: Deflating,
)

/** permessage-deflate as the 101 settled it. */
internal sealed interface Deflating {
    object Off : Deflating

    /**
     * Inbound messages with RSV1 are inflated (with a 15-bit window, which decodes any smaller one); [inbound] says
     * whether our inflater keeps its window. Outbound per [outbound].
     */
    class On(
        val inbound: Takeover,
        val outbound: Outbound,
    ) : Deflating
}

/** How our own messages go once permessage-deflate is on. */
internal sealed interface Outbound {
    /** Deflated with a [windowBits] window (9..15), the deflater kept or reset per message as [takeover] says. */
    class Deflated(
        val windowBits: Int,
        val takeover: Takeover,
    ) : Outbound

    /**
     * Sent as they are, RSV1 clear: the server narrowed our window below what this platform can honour (8 bits on any
     * zlib, anything below 15 on the JVM). RFC 7692 allows uncompressed messages on a deflate connection.
     */
    object Plain : Outbound
}

/** A 101 checked against what was asked: [negotiated], or the [fault] that refuses it. */
internal fun <R> checkSwitch(
    fields: Fields,
    request: WsRequest,
    expectedAccept: String,
    negotiated: (Negotiated) -> R,
    fault: (HandshakeFault) -> R,
): R {
    if (!hasToken(fields, FieldNames.Upgrade, "websocket")) return fault(HandshakeFault.Upgrade)
    if (!hasToken(fields, FieldNames.Connection, "upgrade")) return fault(HandshakeFault.Connection)
    var accepts = 0
    var acceptOk = false
    var protocols = 0
    var protocol = ""
    for (i in 0 until fields.size) {
        if (fields.nameIs(i, FieldNames.SecWebsocketAccept)) {
            accepts++
            acceptOk = fields.valueText(i).trim() == expectedAccept
        } else if (fields.nameIs(i, FieldNames.SecWebsocketProtocol)) {
            protocols++
            protocol = fields.valueText(i).trim()
        }
    }
    if (accepts != 1 || !acceptOk) return fault(HandshakeFault.Accept)
    if (protocols > 1) return fault(HandshakeFault.Subprotocol)
    if (protocols == 1 && request.subprotocols.none { it.text == protocol }) return fault(HandshakeFault.Subprotocol)
    val deflate =
        when (val d = negotiateDeflate(fields, request.compression)) {
            is DeflateAnswer.Settled -> d.deflating
            is DeflateAnswer.Refused -> return fault(d.fault)
        }
    return negotiated(Negotiated(protocol, deflate))
}

private sealed interface DeflateAnswer {
    class Settled(
        val deflating: Deflating,
    ) : DeflateAnswer

    class Refused(
        val fault: HandshakeFault,
    ) : DeflateAnswer
}

/** RFC 7692 §7.1 from the client's side: the response's extensions against our offer. */
private fun negotiateDeflate(
    fields: Fields,
    offer: WsCompression,
): DeflateAnswer {
    val elements = ArrayList<String>()
    for (i in 0 until fields.size) {
        if (!fields.nameIs(i, FieldNames.SecWebsocketExtensions)) continue
        for (element in fields.valueText(i).split(',')) if (element.isNotBlank()) elements.add(element.trim())
    }
    if (elements.isEmpty()) return DeflateAnswer.Settled(Deflating.Off)
    if (offer !is PerMessageDeflate || elements.size != 1) return DeflateAnswer.Refused(HandshakeFault.Extension)
    val parts = elements[0].split(';')
    if (!parts[0].trim().equals("permessage-deflate", ignoreCase = true)) return DeflateAnswer.Refused(HandshakeFault.Extension)
    var serverNoTakeover = false
    var clientNoTakeover = false
    var clientBits = 15
    val seen = HashSet<String>()
    for (k in 1 until parts.size) {
        val p = parts[k].trim()
        if (p.isEmpty()) continue
        val eq = p.indexOf('=')
        val name = (if (eq < 0) p else p.substring(0, eq)).trim().lowercase()
        val value = if (eq < 0) "" else p.substring(eq + 1).trim().removeSurrounding("\"")
        if (!seen.add(name)) return DeflateAnswer.Refused(HandshakeFault.DeflateParameters)
        when (name) {
            "server_no_context_takeover" -> {
                if (eq >= 0) return DeflateAnswer.Refused(HandshakeFault.DeflateParameters)
                serverNoTakeover = true
            }

            "client_no_context_takeover" -> {
                if (eq >= 0) return DeflateAnswer.Refused(HandshakeFault.DeflateParameters)
                clientNoTakeover = true
            }

            "server_max_window_bits" -> {
                val bits = value.toIntOrNull()
                if (bits == null || bits !in 8..15) return DeflateAnswer.Refused(HandshakeFault.DeflateParameters)
            }

            "client_max_window_bits" -> {
                val bits = value.toIntOrNull()
                if (bits == null || bits !in 8..15) {
                    return DeflateAnswer.Refused(HandshakeFault.DeflateParameters)
                }
                clientBits = bits
            }

            else -> {
                return DeflateAnswer.Refused(HandshakeFault.DeflateParameters)
            }
        }
    }
    val ownTakeover = if (clientNoTakeover || offer.client == Takeover.Reset) Takeover.Reset else Takeover.Kept
    // A window narrower than the platform's (zlib widens raw 8 to 9; the JDK has 15 only) means: send uncompressed,
    // which RFC 7692 allows for any message. Inflating the server's messages is unaffected.
    val outbound = if (clientBits < narrowestWindow) Outbound.Plain else Outbound.Deflated(clientBits, ownTakeover)
    val inbound = if (serverNoTakeover) Takeover.Reset else Takeover.Kept
    return DeflateAnswer.Settled(Deflating.On(inbound, outbound))
}

/** Whether a field named [name] lists [token] (comma-separated, case-insensitive). */
private fun hasToken(
    fields: Fields,
    name: com.ditchoom.sansio.FieldName,
    token: String,
): Boolean {
    for (i in 0 until fields.size) {
        if (!fields.nameIs(i, name)) continue
        for (part in fields.valueText(i).split(',')) if (part.trim().equals(token, ignoreCase = true)) return true
    }
    return false
}

/** Unused-parameter guard for a value read only for its side effect. */
internal fun ReadBuffer.skipAll() {
    position(limit())
}

/**
 * [memory] that remembers what it made, so a caller whose callee keeps a buffer with no release of its own (the upgrade
 * request's field list) can give it all back when the connection ends. Lane only.
 */
internal class Remembering(
    private val memory: BufferFactory,
) : BufferFactory by memory {
    private val made = ArrayList<PlatformBuffer>()

    override fun allocate(
        size: ByteCount,
        byteOrder: ByteOrder,
    ): PlatformBuffer = memory.allocate(size, byteOrder).also { made += it }

    /** Gives back everything made; idempotent. */
    fun freeAll() {
        for (b in made) b.freeNativeMemory()
        made.clear()
    }
}
