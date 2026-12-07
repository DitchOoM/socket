package com.ditchoom.socket.quic

import com.ditchoom.socket.ApplicationProtocol
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.testkit.flight.recordedTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** wasmJs has no QUIC: every entry point is refused with [QuicRefusal.Platform.NoQuic], typed, before anything opens. */
class WasmJsQuicRefusalTests {
    private val options = QuicOptions(applicationProtocols = listOf(ApplicationProtocol("test")))
    private val tls = QuicTlsConfig(certChainPath = "unused", privKeyPath = "unused")
    private val local = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress("127.0.0.1", IpFamily.V4), 4433)), "localhost")

    @Test
    fun aConnectIsRefusedAsAValue() =
        recordedTest {
            val refused = assertIs<QuicConnect.Refused>(connectQuic(local, options))
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, refused.refusal)
        }

    @Test
    fun aServeIsRefusedAsAValue() =
        recordedTest {
            val refused = assertIs<QuicServe.Refused>(serveQuic(tls, options))
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, refused.refusal)
        }
}
