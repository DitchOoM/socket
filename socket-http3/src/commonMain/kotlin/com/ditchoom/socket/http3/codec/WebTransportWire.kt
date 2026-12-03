package com.ditchoom.socket.http3.codec

import com.ditchoom.buffer.MalformedTextException
import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.buffer.Utf8
import com.ditchoom.buffer.WriteBuffer
import com.ditchoom.buffer.codec.DecodeContext
import com.ditchoom.buffer.codec.EncodeContext
import com.ditchoom.buffer.stream.StreamProcessor

/** Why a WebTransport session ended: the application error [code] and human-readable [reason]. */
data class WebTransportCloseInfo(
    val code: Int = 0,
    val reason: String = "",
)

/**
 * The outcome of parsing one RFC 9297 capsule off the CONNECT/Capsule byte-stream — the pure,
 * side-effect-free result [WebTransportWire.nextCapsule] returns so the framing is unit-testable and
 * fuzzable independently of the session dispatch it drives (see `WebTransportCapsuleFuzzer`).
 */
internal sealed interface CapsuleParse {
    /** Fewer than one whole capsule is buffered yet — the caller should read more stream bytes. */
    object NeedMore : CapsuleParse

    /** A WT_CLOSE_SESSION capsule: the peer's application close code + reason. */
    data class Close(
        val info: WebTransportCloseInfo,
    ) : CapsuleParse

    /** A WT_DRAIN_SESSION capsule (no value). */
    object Drain : CapsuleParse

    /** A whole session flow-control capsule of [type] was consumed and ignored: flow control is not negotiated (draft-17 §5.1). */
    data class FlowControlSkipped(
        val type: Long,
    ) : CapsuleParse

    /** A whole capsule of some other/unknown type was consumed and skipped (its length honoured). */
    object Skipped : CapsuleParse
}

/**
 * Wire constants and codecs for WebTransport over HTTP/3 (draft-ietf-webtrans-http3 §4 / §6,
 * RFC 9297 Capsule Protocol). Shared by the client ([com.ditchoom.socket.http3.Http3Connection]) and server
 * ([com.ditchoom.socket.http3.Http3ServerConnection]) roles via [com.ditchoom.socket.http3.WebTransportMux].
 *
 * The three byte-level framings WebTransport adds on top of HTTP/3 are:
 *  - **Unidirectional streams** (§4.1): the stream's first varint is [WT_UNI_STREAM_TYPE], then the
 *    Session ID varint, then raw application bytes (no HTTP/3 framing).
 *  - **Bidirectional streams** (§4.2): the stream's first varint is the [WT_BIDI_STREAM_SIGNAL]
 *    frame type, then the Session ID varint, then raw application bytes.
 *  - **Datagrams** (§4.4): the QUIC DATAGRAM payload is `Quarter Stream ID (= sessionId / 4)` then the
 *    application datagram payload, unmodified.
 *
 * Session control rides the CONNECT stream as RFC 9297 capsules **inside HTTP/3 DATA frames** —
 * [WT_CLOSE_SESSION] (graceful close with an application code + reason) and [WT_DRAIN_SESSION].
 */
internal object WebTransportWire {
    /** Unidirectional WebTransport stream type prefix (draft-ietf-webtrans-http3 §4.1). */
    const val WT_UNI_STREAM_TYPE: Long = 0x54

    /** Bidirectional WebTransport stream signal frame type (draft-ietf-webtrans-http3 §4.2). */
    const val WT_BIDI_STREAM_SIGNAL: Long = 0x41

    /** WT_CLOSE_SESSION capsule type (draft-ietf-webtrans-http3 §6): graceful session close. */
    const val WT_CLOSE_SESSION: Long = 0x2843

    /** WT_DRAIN_SESSION capsule type (draft-ietf-webtrans-http3 §5): graceful drain request. */
    const val WT_DRAIN_SESSION: Long = 0x78ae

    /** `WT_BUFFERED_STREAM_REJECTED` (draft-ietf-webtrans-http3-17 §9.5): a data stream with no session to join. */
    const val WT_BUFFERED_STREAM_REJECTED: Long = 0x3994bd84

    /** `WT_SESSION_GONE` (§9.5): the stream's session ended. */
    const val WT_SESSION_GONE: Long = 0x170d7b68

    /** `WT_FLOW_CONTROL_ERROR` (§9.5): a session's flow-control limit was broken. */
    const val WT_FLOW_CONTROL_ERROR: Long = 0x045d4487

    /** `WT_ALPN_ERROR` (§9.5): the session's subprotocol negotiation failed. */
    const val WT_ALPN_ERROR: Long = 0x0817b3dd

    /** `WT_REQUIREMENTS_NOT_MET` (§9.5): the connection lacks a setting or transport parameter WebTransport needs. */
    const val WT_REQUIREMENTS_NOT_MET: Long = 0x212c0d48

    /** Last HTTP/3 code of the WebTransport application slice (draft-ietf-webtrans-http3-17 §4.4, application code 0xffffffff). */
    const val WT_ERROR_LAST: Long = 0x52e5ac983162

    /** `WT_MAX_STREAMS` for bidirectional streams (draft-17 §5.6.2). */
    const val WT_MAX_STREAMS_BIDI: Long = 0x190B4D3F

    /** `WT_MAX_STREAMS` for unidirectional streams (draft-17 §5.6.2). */
    const val WT_MAX_STREAMS_UNI: Long = 0x190B4D40

    /** `WT_MAX_DATA` (draft-17 §5.6.4). */
    const val WT_MAX_DATA: Long = 0x190B4D3D

    /** `WT_DATA_BLOCKED` (draft-17 §5.6.5). */
    const val WT_DATA_BLOCKED: Long = 0x190B4D41

    /** `WT_STREAMS_BLOCKED` for bidirectional streams (draft-17 §5.6.3). */
    const val WT_STREAMS_BLOCKED_BIDI: Long = 0x190B4D43

    /** `WT_STREAMS_BLOCKED` for unidirectional streams (draft-17 §5.6.3). */
    const val WT_STREAMS_BLOCKED_UNI: Long = 0x190B4D44

    /** draft-ietf-webtrans-http3 §6: the application error message is capped at 1024 UTF-8 bytes. */
    const val MAX_CLOSE_REASON_BYTES: Int = 1024

    /**
     * Base of the WebTransport slice of the HTTP/3 error-code space (draft-ietf-webtrans-http3 §4.4).
     * A WebTransport application error code `n` maps to the HTTP/3 code `BASE + n + floor(n / 0x1e)`.
     */
    const val WT_ERROR_BASE: Long = 0x52e4a40fa8db

    /**
     * Map a 32-bit WebTransport application error code [webTransportCode] to the HTTP/3 / QUIC error
     * code that carries it on a RESET_STREAM / STOP_SENDING frame (draft-ietf-webtrans-http3 §4.4).
     *
     * The HTTP/3 error-code space is shared by every extension, so WebTransport codes are remapped to a
     * dedicated slice — `BASE + n + floor(n / 0x1e)` — that skips one value out of every 0x1f to dodge
     * the reserved GREASE codes (`0x1f * N + 0x21`). [webTransportCode] is treated as an unsigned 32-bit
     * value (the draft's domain is `0 .. 2^32 - 1`).
     */
    fun toHttp3ErrorCode(webTransportCode: Long): Long {
        val n = webTransportCode and 0xFFFFFFFFL
        return WT_ERROR_BASE + n + n / 0x1e
    }

    /**
     * Inverse of [toHttp3ErrorCode]: recover the WebTransport application error code from the HTTP/3 /
     * QUIC code observed on a peer's RESET_STREAM / STOP_SENDING (draft-ietf-webtrans-http3 §4.4,
     * `shifted = h - BASE; n = shifted - floor(shifted / 0x1f)`).
     *
     * Defined for codes inside the WebTransport slice (`h >= BASE`). A code below the slice, or one that
     * lands on a skipped GREASE slot, is not a WebTransport code; this still returns the formula's value
     * (the demux paths only feed it codes a WebTransport peer produced via [toHttp3ErrorCode]).
     */
    fun toWebTransportErrorCode(http3Code: Long): Long {
        val shifted = http3Code - WT_ERROR_BASE
        if (shifted < 0) return shifted // not a WebTransport-mapped code; surface the raw offset
        return shifted - shifted / 0x1f
    }

    /**
     * Read a peer's RESET_STREAM / STOP_SENDING code [wire] on a session's stream as a [WebTransportStreamCode]. Total:
     * the two named codes, then the application slice (not on a reserved `0x1f * N + 0x21` slot), else [WebTransportStreamCode.Other].
     */
    fun decodeStreamCode(wire: Long): WebTransportStreamCode =
        when {
            wire == WT_BUFFERED_STREAM_REJECTED -> WebTransportStreamCode.BufferedStreamRejected
            wire == WT_SESSION_GONE -> WebTransportStreamCode.SessionGone
            wire in WT_ERROR_BASE..WT_ERROR_LAST && (wire - 0x21) % 0x1f != 0L ->
                WebTransportStreamCode.Application(WebTransportErrorCode(toWebTransportErrorCode(wire).toUInt()))
            else -> WebTransportStreamCode.Other(wire)
        }

    /** True when [type] is one of the six session flow-control capsules, which this release skips by length. */
    fun isFlowControlCapsule(type: Long): Boolean =
        when (type) {
            WT_MAX_STREAMS_BIDI, WT_MAX_STREAMS_UNI, WT_MAX_DATA, WT_DATA_BLOCKED,
            WT_STREAMS_BLOCKED_BIDI, WT_STREAMS_BLOCKED_UNI,
            -> true
            else -> false
        }

    /**
     * The Quarter Stream ID (RFC 9297 §2.1) that identifies datagrams for the session whose CONNECT
     * stream is [sessionId]. The CONNECT stream is always a client-initiated bidirectional stream, so
     * its id is a multiple of four and the division is exact.
     */
    fun quarterStreamId(sessionId: Long): Long = sessionId / 4

    /** Encoded byte length of a WT_CLOSE_SESSION capsule for [code] + [reason] (truncated to 1024 bytes). */
    fun closeSessionCapsuleSize(reasonUtf8Bytes: Int): Int {
        val valueLen = 4 + reasonUtf8Bytes // u32 error code + reason bytes
        return VarIntCodec.encodedLength(WT_CLOSE_SESSION) + VarIntCodec.encodedLength(valueLen.toLong()) + valueLen
    }

    /** Encoded byte length of a WT_DRAIN_SESSION capsule (Type + zero Length, no value). */
    fun drainSessionCapsuleSize(): Int = VarIntCodec.encodedLength(WT_DRAIN_SESSION) + VarIntCodec.encodedLength(0L)

    /**
     * Write a WT_DRAIN_SESSION capsule (Type, Length=0; the capsule carries no value) to [buffer]
     * (draft-ietf-webtrans-http3 §5). Signals that the session is winding down without closing it.
     */
    fun writeDrainSessionCapsule(buffer: WriteBuffer) {
        VarIntCodec.encode(buffer, WT_DRAIN_SESSION, EncodeContext.Empty)
        VarIntCodec.encode(buffer, 0L, EncodeContext.Empty)
    }

    /**
     * Write a WT_CLOSE_SESSION capsule (Type, Length, `Application Error Code (32)`,
     * `Application Error Message`) to [buffer]. The 32-bit code is written network order via explicit
     * bytes so it does not depend on the buffer's [com.ditchoom.buffer.ByteOrder].
     */
    fun writeCloseSessionCapsule(
        buffer: WriteBuffer,
        code: Int,
        reason: String,
        reasonUtf8Bytes: Int,
    ) {
        val valueLen = 4 + reasonUtf8Bytes
        VarIntCodec.encode(buffer, WT_CLOSE_SESSION, EncodeContext.Empty)
        VarIntCodec.encode(buffer, valueLen.toLong(), EncodeContext.Empty)
        buffer.writeByte((code ushr 24).toByte())
        buffer.writeByte((code ushr 16).toByte())
        buffer.writeByte((code ushr 8).toByte())
        buffer.writeByte(code.toByte())
        // Utf8.Lenient because [reasonUtf8Bytes] — already written into the capsule's Length above —
        // comes from `utf8Size()`, which is this policy's `size`. Buffer guarantees the two agree
        // byte-for-byte on every platform, so the Length cannot describe a different number of bytes
        // than the value that follows it.
        if (reasonUtf8Bytes > 0) buffer.writeText(reason, Utf8.Lenient)
    }

    /**
     * Decode a WT_CLOSE_SESSION capsule **value** (the bytes after Type+Length) of [valueLength] bytes
     * from [buffer], positioned at the start of the value. Returns the application error code + reason.
     * A value shorter than the 4-byte code is malformed (draft-ietf-webtrans-http3 §6).
     */
    fun readCloseSessionValue(
        buffer: ReadBuffer,
        valueLength: Int,
    ): WebTransportCloseInfo {
        if (valueLength < 4) throw Http3StreamException(Http3Violation.WebTransportCloseCapsuleTooShort)
        val code =
            ((buffer.readByte().toInt() and 0xFF) shl 24) or
                ((buffer.readByte().toInt() and 0xFF) shl 16) or
                ((buffer.readByte().toInt() and 0xFF) shl 8) or
                (buffer.readByte().toInt() and 0xFF)
        val reasonBytes = valueLength - 4
        // draft §6: the reason is UTF-8, and invalid UTF-8 is a protocol violation rather than a
        // decoded string. [Utf8.Strict] is what makes that one behaviour everywhere: it raises the
        // common, typed MalformedTextException on every target and rejects atomically. `readString`
        // could not — it surfaced the failure as whatever the host decoder raised, a
        // MalformedInputException on the JVM but a raw JS TypeError on JS/wasmJs, and a JS TypeError
        // is a Throwable that is NOT a Kotlin Exception, so this had to `catch (Throwable)` and hope.
        // (Caught by WebTransportCapsuleFuzzer.)
        val reason =
            if (reasonBytes > 0) {
                try {
                    buffer.readText(reasonBytes, Utf8.Strict)
                } catch (e: MalformedTextException) {
                    throw Http3StreamException(Http3Violation.WebTransportCloseReasonNotUtf8(e))
                }
            } else {
                ""
            }
        return WebTransportCloseInfo(code, reason)
    }

    /**
     * Consume the next whole RFC 9297 capsule buffered in [capsules] — `Type (varint)`,
     * `Length (varint)`, `Value[Length]` — and report what it was, WITHOUT any session side effects.
     * Returns [CapsuleParse.NeedMore] (advancing nothing) when a whole capsule is not yet buffered, so
     * the caller loops: parse-what's-complete, read more, repeat. Malformed *values* (e.g. a
     * WT_CLOSE_SESSION shorter than its 4-byte code) throw a typed [Http3StreamException].
     *
     * The `Length` is a 62-bit QUIC varint and is kept in [Long] end-to-end: the pre-2.0 code narrowed
     * it to [Int] before the bounds check, so a peer-declared length above `Int.MAX_VALUE` wrapped
     * negative, slipped past `available() < total`, and fed a bad count into [ReadBuffer] reads. Holding
     * the running `total` in [Long] and comparing against `available()` in [Long] closes that off; the
     * narrowing to [Int] afterwards is provably safe because `total <= available()`, itself an [Int].
     */
    fun nextCapsule(capsules: StreamProcessor): CapsuleParse {
        if (capsules.available() < 1) return CapsuleParse.NeedMore
        val typeFirst = capsules.peekByte(0).toInt() and 0xFF
        val typeLen = VarIntCodec.lengthFromPrefix(typeFirst)
        if (capsules.available() < typeLen + 1) return CapsuleParse.NeedMore
        val lenFirst = capsules.peekByte(typeLen).toInt() and 0xFF
        val lenLen = VarIntCodec.lengthFromPrefix(lenFirst)
        if (capsules.available() < typeLen + lenLen) return CapsuleParse.NeedMore
        val length = peekVarIntAt(capsules, typeLen) // Long — do NOT narrow before the bounds check
        val total = typeLen.toLong() + lenLen.toLong() + length
        if (capsules.available().toLong() < total) return CapsuleParse.NeedMore
        // total <= available() (an Int), so both narrowings below are safe.
        val totalInt = total.toInt()
        val valueLen = length.toInt()

        // Scoped: capsules decode into owned values (varints + a String reason), so the wire bytes
        // recycle immediately.
        return capsules.readBufferScoped(totalInt) {
            val type = VarIntCodec.decode(this, DecodeContext.Empty)
            VarIntCodec.decode(this, DecodeContext.Empty) // length (already known)
            when (type) {
                WT_CLOSE_SESSION -> CapsuleParse.Close(readCloseSessionValue(this, valueLen))
                WT_DRAIN_SESSION -> CapsuleParse.Drain
                else -> if (isFlowControlCapsule(type)) CapsuleParse.FlowControlSkipped(type) else CapsuleParse.Skipped
            }
        }
    }

    /** Decode the varint at byte [offset] in [processor] (assumes a full varint is buffered there). */
    private fun peekVarIntAt(
        processor: StreamProcessor,
        offset: Int,
    ): Long {
        val first = processor.peekByte(offset).toInt() and 0xFF
        val length = VarIntCodec.lengthFromPrefix(first)
        var value = (first and 0x3F).toLong()
        for (i in 1 until length) {
            value = (value shl 8) or (processor.peekByte(offset + i).toLong() and 0xFF)
        }
        return value
    }
}
