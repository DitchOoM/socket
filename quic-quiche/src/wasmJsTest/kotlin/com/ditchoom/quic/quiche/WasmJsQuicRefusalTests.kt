package com.ditchoom.quic.quiche

import com.ditchoom.address.IpAddress
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicServerOptions
import com.ditchoom.quic.QuicTlsConfig
import com.ditchoom.testkit.fixtures.emptyIdentity
import com.ditchoom.testkit.flight.recordedTest
import com.ditchoom.transport.tls.ApplicationProtocol
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** wasmJs has no QUIC: every entry point is refused with [QuicRefusal.Platform.NoQuic], typed, before anything opens. */
class WasmJsQuicRefusalTests {
    private val options = QuicClientOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))
    private val serverOptions = QuicServerOptions.Default.withApplicationProtocols(listOf(ApplicationProtocol("test")))
    private val tls = QuicTlsConfig.of(emptyIdentity())
    private val local = candidatesDial(listOf(SocketAddress(IpAddress("127.0.0.1"), Port(4433))), "localhost")

    @Test
    fun aConnectIsRefusedAsAValue() =
        recordedTest {
            val refused = assertIs<QuicConnect.Refused>(connectQuic(local, options))
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, refused.refusal)
        }

    @Test
    fun aServeIsRefusedAsAValue() =
        recordedTest {
            val refused = assertIs<QuicServe.Refused>(serveQuic(tls, serverOptions))
            assertEquals<QuicRefusal>(QuicRefusal.Platform.NoQuic, refused.refusal)
        }
}
