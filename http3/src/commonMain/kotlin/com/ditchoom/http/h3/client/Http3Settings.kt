package com.ditchoom.http.h3.client

import com.ditchoom.buffer.ByteCount
import com.ditchoom.buffer.bytes
import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.InternalHttpApi
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.outcome.Value

/**
 * Parsed view of an HTTP/3 peer SETTINGS frame (RFC 9114 §7.2.4 / RFC 9204 §5).
 *
 * A setting the peer omits takes its protocol default: QPACK capacity and blocked-streams default
 * to 0 (RFC 9204 §5), [maxFieldSectionSize] is [FieldSectionLimit.Unlimited], and the
 * switches ([enableConnectProtocol], [h3Datagram]) are [PeerSwitch.NotSent], which means off.
 */
@ExperimentalHttpApi
@Value
public class Http3Settings
    @InternalHttpApi
    constructor(
        @property:InternalHttpApi public val entries: List<Http3Setting>,
    ) {
        private fun value(id: Long): Long? = entries.firstOrNull { it.identifier == id }?.value

        private fun switch(id: Long): PeerSwitch =
            when (value(id)) {
                null -> PeerSwitch.NotSent
                1L -> PeerSwitch.On
                else -> PeerSwitch.Off
            }

        public val qpackMaxTableCapacity: ByteCount get() = (value(Http3SettingId.QPACK_MAX_TABLE_CAPACITY) ?: 0L).bytes
        public val qpackBlockedStreams: Long get() = value(Http3SettingId.QPACK_BLOCKED_STREAMS) ?: 0L

        /** The largest field section the peer takes. */
        public val maxFieldSectionSize: FieldSectionLimit
            get() = value(Http3SettingId.MAX_FIELD_SECTION_SIZE)?.let { FieldSectionLimit.AtMost(it.bytes) } ?: FieldSectionLimit.Unlimited

        /** RFC 9220: whether the peer takes an Extended CONNECT, which WebTransport and a tunnel need. */
        public val enableConnectProtocol: PeerSwitch get() = switch(Http3SettingId.ENABLE_CONNECT_PROTOCOL)

        /** RFC 9297: whether the peer takes HTTP Datagrams (`H3_DATAGRAM`), which WebTransport needs. */
        public val h3Datagram: PeerSwitch get() = switch(Http3SettingId.H3_DATAGRAM)

        /**
         * draft-ietf-webtrans-http3 — the number of concurrent WebTransport sessions the peer will
         * accept (`WEBTRANSPORT_MAX_SESSIONS`); 0 / absent means it accepts none.
         */
        public val wtMaxSessions: Long get() = value(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS) ?: 0L
    }
