package com.ditchoom.http.client

import com.ditchoom.transport.TransportConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The HTTP client connects within 10 s unless the app said otherwise, in its HTTP settings or in the TransportConfig it hands over. */
class ConnectLimitTest {
    @Test
    fun theTransportKeeps15SecondsAndTheHttpClientDialsWith10() {
        assertEquals(15.seconds, TransportConfig.Default.connectTimeout)
        assertEquals(
            10.seconds,
            HttpSettings.Default.connect
                .applyTo(TransportConfig.Default)
                .connectTimeout,
        )
    }

    @Test
    fun aConnectTimeoutTheAppSetInItsTransportConfigWinsOverTheDefaultEvenWhenItIs15Seconds() {
        assertEquals(3.seconds, ConnectLimit.Default.applyTo(TransportConfig.Default.withConnectTimeout(3.seconds)).connectTimeout)
        assertEquals(15.seconds, ConnectLimit.Default.applyTo(TransportConfig.Default.withConnectTimeout(15.seconds)).connectTimeout)
    }

    @Test
    fun theHttpSettingWinsOverTheTransportConfig() {
        val settings = HttpSettings.Default.withConnect(ConnectLimit.After.of(7.seconds))
        assertEquals(7.seconds, settings.connect.applyTo(TransportConfig.Default.withConnectTimeout(3.seconds)).connectTimeout)
    }

    @Test
    fun aSetTimeoutIsPartOfTheConfigsIdentity() {
        assertNotEquals(TransportConfig.Default, TransportConfig.Default.withConnectTimeout(15.seconds))
        assertEquals(TransportConfig.Default.withConnectTimeout(4.seconds), TransportConfig.Default.withConnectTimeout(4.seconds))
    }

    @Test
    fun theLimitIsChecked() {
        for (bad in listOf(0.seconds, (-1).seconds, kotlin.time.Duration.INFINITE)) {
            try {
                ConnectLimit.After.of(bad)
                throw AssertionError("$bad was accepted")
            } catch (_: HttpSettingOutOfRange) {
                assertTrue(true)
            }
        }
    }
}
