package com.ditchoom.socket.http3

import com.ditchoom.buffer.ReadBuffer
import com.ditchoom.socket.http3.codec.Http3ErrorCode

// The HTTP/3 Datagram framing of WebTransport (RFC 9297 §2.1, draft-ietf-webtrans-http3-17 §4.5): a QUIC DATAGRAM is the
// session's Quarter Stream ID as a varint, then the application's payload unmodified.

/** Why a received datagram is a connection error: the peer broke RFC 9297's framing, so the connection closes with [errorCode]. */
internal sealed interface DatagramViolation {
    /** The `H3_DATAGRAM_ERROR` the connection closes with. */
    val errorCode: Long get() = Http3ErrorCode.DATAGRAM_ERROR

    /** The datagram ended inside, or before, its Quarter Stream ID. */
    data object TooShort : DatagramViolation

    /** The Quarter Stream ID, [quarter], is over 2^60-1: no QUIC stream id divides to it. */
    data class QuarterIdTooLarge(
        val quarter: Long,
    ) : DatagramViolation
}

/** The session id (its CONNECT stream's id) a Quarter Stream ID names: a client-initiated bidirectional id, always. */
internal fun sessionIdOfQuarter(quarter: Long): Long = quarter * 4

private const val LARGEST_QUARTER: Long = (1L shl 60) - 1

/**
 * Reads the Quarter Stream ID off the front of [lent] in place, leaving [lent] at its payload, and calls [onQuarter] with
 * it, or [onViolation]. Inline and byte by byte: no boxed varint, so a datagram costs no allocation here.
 */
internal inline fun readQuarterId(
    lent: ReadBuffer,
    onQuarter: (Long) -> Unit,
    onViolation: (DatagramViolation) -> Unit,
) {
    if (lent.remaining() < 1) return onViolation(DatagramViolation.TooShort)
    val first = lent.readByte().toInt() and 0xFF
    val rest = (1 shl (first ushr 6)) - 1
    if (lent.remaining() < rest) return onViolation(DatagramViolation.TooShort)
    var value = (first and 0x3F).toLong()
    repeat(rest) { value = (value shl 8) or (lent.readByte().toLong() and 0xFF) }
    if (value > LARGEST_QUARTER) return onViolation(DatagramViolation.QuarterIdTooLarge(value))
    onQuarter(value)
}
