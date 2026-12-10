package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import kotlin.test.Test
import kotlin.test.assertEquals

/** What each role sends, per version it can honour. */
class WebTransportAdvertisementTests {
    private fun ids(entries: List<Http3Setting>) = entries.map { it.identifier }

    @Test
    fun server_withReliableReset_sendsEveryEntry() {
        assertEquals(
            listOf(
                Http3Setting(Http3SettingId.ENABLE_CONNECT_PROTOCOL, 1L),
                Http3Setting(Http3SettingId.H3_DATAGRAM, 1L),
                Http3Setting(Http3SettingId.WT_ENABLED, 1L),
                Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, 16L),
                Http3Setting(Http3SettingId.ENABLE_WEBTRANSPORT, 1L),
            ),
            WebTransportAdvertisement.server(16u, ReliableReset.Available),
        )
    }

    @Test
    fun server_withoutReliableReset_neverOffersDraft17() {
        val sent = WebTransportAdvertisement.server(1u, ReliableReset.Unavailable)
        assertEquals(
            listOf(
                Http3SettingId.ENABLE_CONNECT_PROTOCOL,
                Http3SettingId.H3_DATAGRAM,
                Http3SettingId.WEBTRANSPORT_MAX_SESSIONS,
                Http3SettingId.ENABLE_WEBTRANSPORT,
            ),
            ids(sent),
        )
    }

    @Test
    fun client_acceptsNoSessionsAndSendsNoExtendedConnect() {
        assertEquals(
            listOf(
                Http3Setting(Http3SettingId.H3_DATAGRAM, 1L),
                Http3Setting(Http3SettingId.WT_ENABLED, 1L),
                Http3Setting(Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, 0L),
                Http3Setting(Http3SettingId.ENABLE_WEBTRANSPORT, 1L),
            ),
            WebTransportAdvertisement.client(ReliableReset.Available),
        )
        assertEquals(
            listOf(Http3SettingId.H3_DATAGRAM, Http3SettingId.WEBTRANSPORT_MAX_SESSIONS, Http3SettingId.ENABLE_WEBTRANSPORT),
            ids(WebTransportAdvertisement.client(ReliableReset.Unavailable)),
        )
    }

    @Test
    fun noRoleSendsSessionFlowControl() {
        val flowControl =
            setOf(
                Http3SettingId.WT_INITIAL_MAX_STREAMS_UNI,
                Http3SettingId.WT_INITIAL_MAX_STREAMS_BIDI,
                Http3SettingId.WT_INITIAL_MAX_DATA,
            )
        for (reset in ReliableReset.entries) {
            assertEquals(emptySet(), ids(WebTransportAdvertisement.server(4u, reset)).toSet() intersect flowControl)
            assertEquals(emptySet(), ids(WebTransportAdvertisement.client(reset)).toSet() intersect flowControl)
        }
    }

    @Test
    fun whatARoleSendsIsWhatItsPeerReadsAsTheBestVersion() {
        for (reset in ReliableReset.entries) {
            val peer = PeerTransport(PeerDatagrams.Allowed, reset)
            val expected = if (reset == ReliableReset.Available) WebTransportVersion.Draft17 else WebTransportVersion.Legacy
            assertEquals(
                WebTransportPeerSupport.Supported(expected),
                WebTransportPeer.evaluate(WebTransportAdvertisement.server(1u, reset), SettingsSender.Server, reset, peer),
            )
            assertEquals(
                WebTransportPeerSupport.Supported(expected),
                WebTransportPeer.evaluate(WebTransportAdvertisement.client(reset), SettingsSender.Client, reset, peer),
            )
        }
    }

    @Test
    fun protocolToken_perVersion() {
        assertEquals("webtransport", WebTransportAdvertisement.protocolToken(WebTransportVersion.Legacy))
        assertEquals("webtransport-h3", WebTransportAdvertisement.protocolToken(WebTransportVersion.Draft17))
    }
}
