package com.ditchoom.http.h3.client

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.outcome.Value

/**
 * Parsed view of an HTTP/3 peer SETTINGS frame (RFC 9114 §7.2.4 / RFC 9204 §5).
 *
 * Wraps the raw [entries] and surfaces the settings this client cares about. A setting
 * the peer omits takes its protocol default: QPACK capacity and blocked-streams default
 * to 0 (RFC 9204 §5), [maxFieldSectionSize] is unbounded (`null`), and the Extended
 * CONNECT protocol (RFC 9220, needed for WebTransport) is off unless advertised as 1.
 */
@Value
class Http3Settings(
    val entries: List<Http3Setting>,
) {
    private fun value(id: Long): Long? = entries.firstOrNull { it.identifier == id }?.value

    val qpackMaxTableCapacity: ByteCount get() = (value(Http3SettingId.QPACK_MAX_TABLE_CAPACITY) ?: 0L).bytes
    val qpackBlockedStreams: Long get() = value(Http3SettingId.QPACK_BLOCKED_STREAMS) ?: 0L
    val maxFieldSectionSize: Long? get() = value(Http3SettingId.MAX_FIELD_SECTION_SIZE)
    val enableConnectProtocol: Boolean get() = value(Http3SettingId.ENABLE_CONNECT_PROTOCOL) == 1L

    /** RFC 9297 — the peer enabled HTTP Datagrams (`H3_DATAGRAM = 1`). Required for WebTransport. */
    val h3DatagramEnabled: Boolean get() = value(Http3SettingId.H3_DATAGRAM) == 1L

    /**
     * draft-ietf-webtrans-http3 — the number of concurrent WebTransport sessions the peer will
     * accept (`WEBTRANSPORT_MAX_SESSIONS`); 0 / absent means it accepts none.
     */
    val wtMaxSessions: Long get() = value(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS) ?: 0L
}
