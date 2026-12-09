package com.ditchoom.socket.tcp

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.outcome.orReturn
import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.ClientSocket
import com.ditchoom.socket.ProtocolNegotiation
import com.ditchoom.socket.Tls
import com.ditchoom.socket.TlsConfig
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.testkit.skip.SkipReason
import com.ditchoom.socket.testkit.skip.recordSkip
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.AssumptionViolatedException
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
            if (host == null || port == null) {
                val detail = "no alpnHost/alpnPort instrumentation arguments (an off-device h2 TLS server)"
                // CI passes alpnRequired=1: a lane that stopped hosting the server must go red, not skip.
                if (args.getString("alpnRequired") == "1") fail("alpnRequired=1 but $detail")
                recordSkip(AlpnInstrumentedTest::class, SkipReason.HarnessUnreachableFromDevice(detail))
                throw AssumptionViolatedException("SKIPPED: $detail")
            }
            val tls = TlsConfig.Insecure.withApplicationProtocols(listOf(ApplicationProtocol.H2))
            val socket =
                ClientSocket.connect(host, port, (TransportConfig.Default.withConnectTimeout(10.seconds)).withTls(tls)).orReturn {
                    error("no connection: $it")
                }
            try {
                assertEquals(
                    "API ${Build.VERSION.SDK_INT}",
                    ProtocolNegotiation.Agreed(ApplicationProtocol.H2),
                    (socket.tls as Tls.Negotiated).alpn,
                )
            } finally {
                socket.close()
            }
        }
}
