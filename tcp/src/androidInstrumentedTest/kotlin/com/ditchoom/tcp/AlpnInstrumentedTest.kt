@file:OptIn(InternalSocketApi::class)

package com.ditchoom.tcp

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ditchoom.address.Dial
import com.ditchoom.leakkit.leaked
import com.ditchoom.outcome.orReturn
import com.ditchoom.testkit.skip.SkipReason
import com.ditchoom.testkit.skip.recordSkip
import com.ditchoom.transport.ApplicationProtocol
import com.ditchoom.transport.InternalSocketApi
import com.ditchoom.transport.ProtocolNegotiation
import com.ditchoom.transport.TcpConnection
import com.ditchoom.transport.Tls
import com.ditchoom.transport.TlsConfig
import com.ditchoom.transport.TransportConfig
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
            val tls = TlsConfig.Insecure.withApplicationProtocols(listOf(ApplicationProtocol.Http2))
            val socket =
                TcpConnection
                    .connect(
                        Dial(host, port),
                        (TransportConfig.Default.leaked().withConnectTimeout(10.seconds)).withTls(tls),
                    ).orReturn {
                        error("no connection: $it")
                    }
            try {
                assertEquals(
                    "API ${Build.VERSION.SDK_INT}",
                    ProtocolNegotiation.Agreed(ApplicationProtocol.Http2),
                    (socket.tls as Tls.Negotiated).alpn,
                )
            } finally {
                socket.close()
            }
        }
}
