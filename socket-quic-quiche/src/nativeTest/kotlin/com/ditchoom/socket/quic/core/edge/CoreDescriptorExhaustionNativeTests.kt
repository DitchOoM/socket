package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.DescriptorExhaustion
import com.ditchoom.socket.DescriptorLimit
import com.ditchoom.socket.DescriptorTable
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.TransportConfig
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicListener
import com.ditchoom.socket.quic.QuicPeer
import com.ditchoom.socket.quic.QuicServe
import com.ditchoom.socket.quic.QuicSocketFault
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.core.testing.platformTlsConfig
import com.ditchoom.socket.quic.serveQuicOnCore
import com.ditchoom.socket.testkit.atDescriptorLimit
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.seconds

/**
 * A QUIC connect with no descriptor left ends as [QuicSocketFault.DescriptorsExhausted] with the limit, not as
 * `NoUsablePath` or `OpenRefused(Unmapped)`. The limit is lowered in this process, so `EMFILE` is forced whatever the
 * runner's `ulimit -n`.
 */
class CoreDescriptorExhaustionNativeTests {
    @Test
    fun aConnectWithNoDescriptorLeftEndsWithTheExhaustionAndTheLimit() =
        recordedBlocking {
            val listener =
                assertIs<QuicServe.Serving<QuicListener>>(
                    serveQuicOnCore(0, LOOPBACK, platformTlsConfig(), coreTestOptions),
                ).value
            val serving = launch { listener.handleConnections { it.awaitEnd() } }
            try {
                val peer = QuicPeer.Candidates(listOf(QuicEndpoint(ResolvedAddress(LOOPBACK, IpFamily.V4), listener.port)), "localhost")
                // Warm: a first connect sets up what the core opens once per process (its loops, their pollers).
                assertIs<QuicConnect.Connected<Unit>>(connectQuicOnCore(peer, coreTestOptions, TransportConfig(), TIMEOUT) { })
                val (limit, connect) =
                    atDescriptorLimit(spare = 0) { limit ->
                        limit to connectQuicOnCore(peer, coreTestOptions, TransportConfig(), TIMEOUT) { }
                    }
                val failed = assertIs<QuicConnect.Failed>(connect, "$connect")
                val socketFailed = assertIs<QuicConnectionEnd.Network.SocketFailed>(failed.end, "${failed.end}")
                val fault = assertIs<QuicSocketFault.DescriptorsExhausted>(socketFailed.fault, "${socketFailed.fault}")
                assertEquals(DescriptorExhaustion(DescriptorTable.Process, DescriptorLimit.Soft(limit)), fault.exhaustion)
            } finally {
                serving.cancel()
                listener.close()
            }
        }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val TIMEOUT = 10.seconds
    }
}
