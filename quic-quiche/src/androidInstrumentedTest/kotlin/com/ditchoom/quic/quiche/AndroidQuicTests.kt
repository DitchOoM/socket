package com.ditchoom.quic.quiche

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.ditchoom.address.Dial
import com.ditchoom.buffer.bytes
import com.ditchoom.leakkit.leaked
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicStreamId
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * Android instrumented tests — runs on real device/emulator (API 28+).
 * Validates JNI native lib loads and QUIC entry points work.
 */
@RunWith(AndroidJUnit4::class)
class AndroidQuicTests {
    @Test
    fun nativeLibLoads() {
        System.loadLibrary("quiche_jni")
        System.loadLibrary("ditchoom_qnet")
    }

    @Test
    fun aConnectToAnUnreachableHostAnswersNotConnected() =
        recordedBlocking(Dispatchers.IO) {
            val opts = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
            // A documentation address (RFC 5737) routes nowhere: the connect wires up the native lib, answers why it did
            // not connect as a value within its timeout, and never runs the block.
            var ran = false
            val connect =
                connectQuicOnCore(Dial("192.0.2.1", 443), opts, TransportConfig.Default.leaked(), 1.seconds) {
                    ran =
                        true
                }
            assertTrue("a connect to an unreachable host answered $connect", connect is QuicConnect.NotConnected)
            assertFalse("the block ran for an unreachable host", ran)
        }

    @Test
    fun quicOptionsValidates() {
        val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("h3")))
        assertTrue(options.applicationProtocols.isNotEmpty())
        assertTrue(options.maxUdpPayloadSize >= 1200.bytes)
    }

    @Test
    fun quicStreamIdEncoding() {
        val clientBidi = QuicStreamId(0)
        assertTrue(clientBidi.isClientInitiated)
        assertTrue(clientBidi.isBidirectional)

        val serverBidi = QuicStreamId(1)
        assertTrue(serverBidi.isServerInitiated)
        assertTrue(serverBidi.isBidirectional)
    }

    @Test
    fun quicErrorMapping() {
        val error = QuicError.fromTransportCode(0x0)
        assertTrue(error is QuicError.NoError)

        val refused = QuicError.fromTransportCode(0x2)
        assertTrue(refused is QuicError.ConnectionRefused)
    }
}
