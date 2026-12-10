package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId

/** The WebTransport SETTINGS an endpoint sends (draft-ietf-webtrans-http3-17 §3.1, §7.1). */
internal object WebTransportAdvertisement {
    /**
     * The entries a server sends: Extended CONNECT, HTTP Datagrams, `WEBTRANSPORT_MAX_SESSIONS` = [sessions], the
     * draft-02 toggle, and `WT_ENABLED` only when it has reliable reset ([local]), so [WebTransportVersion.Draft17]
     * is never offered without it. No `WT_INITIAL_MAX_*` entry is sent: session flow control stays off.
     */
    fun server(
        sessions: UInt,
        local: ReliableReset,
    ): List<Http3Setting> =
        buildList {
            add(Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L))
            add(Http3Setting(Http3SettingId.H3_DATAGRAM, 1L))
            if (local == ReliableReset.Available) add(Http3Setting(Http3SettingId.WT_ENABLED, 1L))
            add(Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, sessions.toLong()))
            add(Http3Setting(Http3SettingId.ENABLE_WEBTRANSPORT, 1L))
        }

    /** The entries a client sends: as a server's, but it accepts no sessions (count 0) and sends no Extended CONNECT. */
    fun client(local: ReliableReset): List<Http3Setting> =
        buildList {
            add(Http3Setting(Http3SettingId.H3_DATAGRAM, 1L))
            if (local == ReliableReset.Available) add(Http3Setting(Http3SettingId.WT_ENABLED, 1L))
            add(Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, 0L))
            add(Http3Setting(Http3SettingId.ENABLE_WEBTRANSPORT, 1L))
        }

    /** The Extended CONNECT `:protocol` token a client sends for [version]. */
    fun protocolToken(version: WebTransportVersion): String =
        when (version) {
            WebTransportVersion.Legacy -> "webtransport"
            WebTransportVersion.Draft17 -> "webtransport-h3"
        }
}
