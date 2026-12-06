package com.ditchoom.socket

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.time.Duration.Companion.seconds

/**
 * Client ALPN on the device's own TLS stack: API 29+ through `SSLParameters`, API 28 through the platform
 * Conscrypt's hidden methods. The server is off-device (`openssl s_server -alpn h2`, reached from an
 * emulator at 10.0.2.2), named by the `alpnHost` / `alpnPort` instrumentation arguments.
 */
@RunWith(AndroidJUnit4::class)
class AlpnInstrumentedTest {
    @Test
    fun offeringH2ToAnH2ServerAgrees() =
        runBlocking {
            val args = InstrumentationRegistry.getArguments()
            val host = args.getString("alpnHost")
            val port = args.getString("alpnPort")?.toIntOrNull()
            assumeTrue(
                "SKIPPED: no alpnHost/alpnPort instrumentation arguments (an off-device h2 TLS server)",
                host != null && port != null,
            )
            val tls = TlsConfig.Insecure.withApplicationProtocols(listOf(ApplicationProtocol.H2))
            val socket = ClientSocket.connectTls(port!!, host, tls, TransportConfig(connectTimeout = 10.seconds))
            try {
                assertEquals(
                    "API ${Build.VERSION.SDK_INT}",
                    ProtocolNegotiation.Agreed(ApplicationProtocol.H2),
                    socket.handshake.applicationProtocol,
                )
            } finally {
                socket.close()
            }
        }
}
