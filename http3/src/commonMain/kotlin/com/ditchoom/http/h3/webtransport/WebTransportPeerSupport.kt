package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.ExperimentalHttpApi
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3Violation

/** The WebTransport-over-HTTP/3 wire variants an endpoint can speak. */
@ExperimentalHttpApi
public enum class WebTransportVersion {
    /** The draft-02 and draft-07 codepoints (`ENABLE_WEBTRANSPORT`, `WEBTRANSPORT_MAX_SESSIONS`) and the `webtransport` token. */
    Legacy,

    /** draft-ietf-webtrans-http3-17: `SETTINGS_WT_ENABLED`, the `webtransport-h3` token, reliable stream reset. */
    Draft17,
}

/** A capability WebTransport needs from a peer. */
@ExperimentalHttpApi
public enum class WebTransportRequirement {
    /** `SETTINGS_ENABLE_CONNECT_PROTOCOL` = 1 (RFC 9220), required of a server. */
    ExtendedConnect,

    /** `SETTINGS_H3_DATAGRAM` = 1 (RFC 9297). */
    HttpDatagrams,

    /** A WebTransport setting naming a version this endpoint speaks. */
    WebTransportSetting,

    /** A `max_datagram_frame_size` transport parameter above 0 (RFC 9221). */
    TransportDatagrams,

    /** The `reset_stream_at` transport parameter on both endpoints, which only [WebTransportVersion.Draft17] needs. */
    ReliableReset,
}

/** Which end sent the SETTINGS being judged. */
internal enum class SettingsSender { Server, Client }

/** Whether a QUIC endpoint supports RESET_STREAM_AT (the `reset_stream_at` transport parameter). */
internal enum class ReliableReset { Available, Unavailable }

/** Whether a peer's `max_datagram_frame_size` transport parameter is above 0. */
internal enum class PeerDatagrams { Allowed, Absent }

/** What a peer's QUIC transport parameters say that WebTransport depends on. */
internal data class PeerTransport(
    val datagrams: PeerDatagrams,
    val reliableReset: ReliableReset,
)

/** The verdict on a peer's SETTINGS and transport parameters. */
internal sealed interface WebTransportPeerSupport {
    /** Sessions can run, speaking [version]. */
    data class Supported(
        val version: WebTransportVersion,
    ) : WebTransportPeerSupport

    /** Sessions cannot run: the peer lacks every one of [missing]. Never empty. */
    data class Lacking(
        val missing: Set<WebTransportRequirement>,
    ) : WebTransportPeerSupport

    /** The SETTINGS themselves are invalid; the connection is closed with [violation]'s code. */
    data class Malformed(
        val violation: Http3Violation,
    ) : WebTransportPeerSupport
}

/** Judges a peer's SETTINGS (draft-ietf-webtrans-http3-17 §3.1, §7.1) and picks the wire version. */
internal object WebTransportPeer {
    /**
     * [Draft17][WebTransportVersion.Draft17] is chosen when the peer names it (a server by `WT_ENABLED` = 1; a client by
     * `WT_ENABLED`, or by naming no legacy version at all, §7.1) and both ends have reliable reset; otherwise
     * [Legacy][WebTransportVersion.Legacy] when the peer names a legacy codepoint.
     * A legacy server names itself by a positive `WEBTRANSPORT_MAX_SESSIONS`, or by `ENABLE_WEBTRANSPORT` = 1 when
     * that count is absent; a legacy client by either codepoint, since its own count is 0.
     */
    fun evaluate(
        entries: List<Http3Setting>,
        sender: SettingsSender,
        local: ReliableReset,
        peer: PeerTransport,
    ): WebTransportPeerSupport {
        fun value(id: Long): Long? = entries.firstOrNull { it.identifier == id }?.value
        val enabled = value(Http3SettingId.WT_ENABLED)
        if (sender == SettingsSender.Server && enabled != null && enabled > 1L) {
            return WebTransportPeerSupport.Malformed(Http3Violation.WebTransportH3.WebTransportEnabledOutOfRange(enabled))
        }
        val maxSessions = value(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS)
        val legacyToggle = value(Http3SettingId.ENABLE_WEBTRANSPORT) == 1L
        val namesLegacy =
            when (sender) {
                SettingsSender.Server -> if (maxSessions != null) maxSessions > 0 else legacyToggle
                SettingsSender.Client -> legacyToggle || (maxSessions != null && maxSessions > 0)
            }
        val namesDraft17 =
            when (sender) {
                SettingsSender.Server -> enabled == 1L
                SettingsSender.Client -> enabled != null || !namesLegacy
            }
        val bothReliable = local == ReliableReset.Available && peer.reliableReset == ReliableReset.Available

        val missing = mutableSetOf<WebTransportRequirement>()
        if (sender == SettingsSender.Server && value(Http3SettingId.ENABLE_CONNECT_PROTOCOL) != 1L) {
            missing += WebTransportRequirement.ExtendedConnect
        }
        if (value(Http3SettingId.H3_DATAGRAM) != 1L) missing += WebTransportRequirement.HttpDatagrams
        if (peer.datagrams == PeerDatagrams.Absent) missing += WebTransportRequirement.TransportDatagrams
        if (!namesDraft17 && !namesLegacy) missing += WebTransportRequirement.WebTransportSetting
        if (namesDraft17 && !namesLegacy && !bothReliable) missing += WebTransportRequirement.ReliableReset
        if (missing.isNotEmpty()) return WebTransportPeerSupport.Lacking(missing)
        return WebTransportPeerSupport.Supported(
            if (namesDraft17 && bothReliable) WebTransportVersion.Draft17 else WebTransportVersion.Legacy,
        )
    }
}
