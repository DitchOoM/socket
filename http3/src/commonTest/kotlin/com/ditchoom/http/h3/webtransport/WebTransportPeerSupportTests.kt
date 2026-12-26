package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.Http3ErrorCode
import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.Http3Violation
import kotlin.test.Test
import kotlin.test.assertEquals

/** The version table: each pair of SETTINGS and transport parameters judged to one [WebTransportPeerSupport]. */
class WebTransportPeerSupportTests {
    private val ok = PeerTransport(PeerDatagrams.Allowed, ReliableReset.Available)
    private val noReset = PeerTransport(PeerDatagrams.Allowed, ReliableReset.Unavailable)

    private fun settings(vararg pairs: Pair<Long, Long>) = pairs.map { Http3Setting(it.first, it.second) }

    private fun judge(
        entries: List<Http3Setting>,
        sender: SettingsSender = SettingsSender.Server,
        local: ReliableReset = ReliableReset.Available,
        peer: PeerTransport = ok,
    ) = WebTransportPeer.evaluate(entries, sender, local, peer)

    private val connect = Http3SettingId.ENABLE_CONNECT_PROTOCOL to 1L
    private val datagram = Http3SettingId.H3_DATAGRAM to 1L

    private fun supported(version: WebTransportVersion) = WebTransportPeerSupport.Supported(version)

    private fun lacking(vararg missing: WebTransportRequirement) = WebTransportPeerSupport.Lacking(missing.toSet())

    @Test
    fun server_draft17_whenBothSendItAndBothHaveReliableReset() {
        assertEquals(supported(WebTransportVersion.Draft17), judge(settings(connect, datagram, Http3SettingId.WT_ENABLED to 1L)))
    }

    @Test
    fun server_draft17AndLegacy_fallsBackToLegacyWithoutReliableReset() {
        val both =
            settings(connect, datagram, Http3SettingId.WT_ENABLED to 1L, Http3SettingId.WEBTRANSPORT_MAX_SESSIONS to 4L)
        assertEquals(supported(WebTransportVersion.Legacy), judge(both, local = ReliableReset.Unavailable))
        assertEquals(supported(WebTransportVersion.Legacy), judge(both, peer = noReset))
        assertEquals(supported(WebTransportVersion.Draft17), judge(both))
    }

    @Test
    fun server_draft17Only_lacksReliableResetWhenEitherEndHasNone() {
        val only = settings(connect, datagram, Http3SettingId.WT_ENABLED to 1L)
        assertEquals(lacking(WebTransportRequirement.ReliableReset), judge(only, local = ReliableReset.Unavailable))
        assertEquals(lacking(WebTransportRequirement.ReliableReset), judge(only, peer = noReset))
    }

    @Test
    fun server_wtEnabledAboveOne_isSettingsError() {
        val result = judge(settings(connect, datagram, Http3SettingId.WT_ENABLED to 2L))
        assertEquals(WebTransportPeerSupport.Malformed(Http3Violation.WebTransportH3.WebTransportEnabledOutOfRange(2L)), result)
        assertEquals(
            Http3ErrorCode.SETTINGS_ERROR,
            (result as WebTransportPeerSupport.Malformed).violation.errorCode,
        )
    }

    @Test
    fun server_wtEnabledZero_isNotAWebTransportSetting() {
        assertEquals(
            lacking(WebTransportRequirement.WebTransportSetting),
            judge(settings(connect, datagram, Http3SettingId.WT_ENABLED to 0L)),
        )
    }

    @Test
    fun server_legacyCount_isAuthoritativeWhenPresent() {
        val toggleAndZero =
            settings(connect, datagram, Http3SettingId.ENABLE_WEBTRANSPORT to 1L, Http3SettingId.WEBTRANSPORT_MAX_SESSIONS to 0L)
        assertEquals(lacking(WebTransportRequirement.WebTransportSetting), judge(toggleAndZero))
        assertEquals(
            supported(WebTransportVersion.Legacy),
            judge(settings(connect, datagram, Http3SettingId.WEBTRANSPORT_MAX_SESSIONS to 1L)),
        )
    }

    @Test
    fun server_aioquicDraft02Only_isLegacy() {
        assertEquals(
            supported(WebTransportVersion.Legacy),
            judge(settings(connect, datagram, Http3SettingId.ENABLE_WEBTRANSPORT to 1L)),
        )
    }

    @Test
    fun server_missingPiecesAreEachNamed() {
        assertEquals(
            lacking(
                WebTransportRequirement.ExtendedConnect,
                WebTransportRequirement.HttpDatagrams,
                WebTransportRequirement.TransportDatagrams,
                WebTransportRequirement.WebTransportSetting,
            ),
            judge(emptyList(), peer = PeerTransport(PeerDatagrams.Absent, ReliableReset.Available)),
        )
        assertEquals(
            lacking(WebTransportRequirement.ExtendedConnect),
            judge(settings(datagram, Http3SettingId.ENABLE_WEBTRANSPORT to 1L)),
        )
        assertEquals(
            lacking(WebTransportRequirement.HttpDatagrams),
            judge(settings(connect, Http3SettingId.ENABLE_WEBTRANSPORT to 1L)),
        )
        assertEquals(
            lacking(WebTransportRequirement.TransportDatagrams),
            judge(
                settings(connect, datagram, Http3SettingId.ENABLE_WEBTRANSPORT to 1L),
                peer = PeerTransport(PeerDatagrams.Absent, ReliableReset.Available),
            ),
        )
    }

    @Test
    fun client_namingNoLegacyVersion_selectsDraft17() {
        assertEquals(supported(WebTransportVersion.Draft17), judge(settings(datagram), SettingsSender.Client))
        assertEquals(
            supported(WebTransportVersion.Draft17),
            judge(settings(datagram, Http3SettingId.WT_ENABLED to 1L), SettingsSender.Client),
        )
    }

    @Test
    fun client_legacyOnly_selectsLegacy_andIgnoresItsZeroSessionCount() {
        val legacy =
            settings(datagram, Http3SettingId.ENABLE_WEBTRANSPORT to 1L, Http3SettingId.WEBTRANSPORT_MAX_SESSIONS to 0L)
        assertEquals(supported(WebTransportVersion.Legacy), judge(legacy, SettingsSender.Client))
    }

    @Test
    fun client_wtEnabledAboveOne_isIgnored() {
        assertEquals(
            supported(WebTransportVersion.Draft17),
            judge(settings(datagram, Http3SettingId.WT_ENABLED to 7L), SettingsSender.Client),
        )
    }

    @Test
    fun client_draft17WithoutReliableReset_lacksIt_unlessItAlsoNamesLegacy() {
        assertEquals(
            lacking(WebTransportRequirement.ReliableReset),
            judge(settings(datagram), SettingsSender.Client, peer = noReset),
        )
        assertEquals(
            supported(WebTransportVersion.Legacy),
            judge(
                settings(datagram, Http3SettingId.WT_ENABLED to 1L, Http3SettingId.ENABLE_WEBTRANSPORT to 1L),
                SettingsSender.Client,
                peer = noReset,
            ),
        )
    }

    @Test
    fun client_needsNoExtendedConnect() {
        assertEquals(
            supported(WebTransportVersion.Legacy),
            judge(settings(datagram, Http3SettingId.ENABLE_WEBTRANSPORT to 1L), SettingsSender.Client),
        )
    }
}
