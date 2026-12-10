package com.ditchoom.http.h3.webtransport

import com.ditchoom.http.h3.Http3Setting
import com.ditchoom.http.h3.Http3SettingId
import com.ditchoom.http.h3.client.Http3Settings
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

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
        assertTrue(s.enableConnectProtocol)
        assertTrue(s.h3DatagramEnabled)
        assertEquals(42L, s.wtMaxSessions)
    }

    @Test
    fun defaults_whenAbsent() {
        val s = Http3Settings(emptyList())
        assertFalse(s.enableConnectProtocol)
        assertFalse(s.h3DatagramEnabled)
        assertEquals(0L, s.wtMaxSessions)
    }
}
