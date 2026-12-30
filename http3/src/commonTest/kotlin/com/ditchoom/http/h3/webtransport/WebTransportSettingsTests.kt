package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.client.Http3Settings
import com.ditchoom.http.h3.client.PeerSwitch
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Phase 0 — pure, deterministic tests for WebTransport SETTINGS (no I/O): the [Http3Settings]
 * capability accessors.
 */
class WebTransportSettingsTests {
    private fun settings(vararg pairs: Pair<Long, Long>): Http3Settings = Http3Settings(pairs.map { Http3Setting(it.first, it.second) })

    @Test
    fun accessors_readEachSetting() {
        val s =
            settings(
                Http3SettingId.ENABLE_CONNECT_PROTOCOL to 1L,
                Http3SettingId.H3_DATAGRAM to 1L,
                Http3SettingId.WEBTRANSPORT_MAX_SESSIONS to 42L,
            )
        assertEquals(PeerSwitch.On, s.enableConnectProtocol)
        assertEquals(PeerSwitch.On, s.h3Datagram)
        assertEquals(42L, s.wtMaxSessions)
    }

    @Test
    fun defaults_whenAbsent() {
        val s = Http3Settings(emptyList())
        assertEquals(PeerSwitch.NotSent, s.enableConnectProtocol)
        assertEquals(PeerSwitch.NotSent, s.h3Datagram)
        assertEquals(0L, s.wtMaxSessions)
    }
}
