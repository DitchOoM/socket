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
import platform.posix.close
import platform.posix.dup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.fail
import kotlin.time.Duration.Companion.seconds

/**
 * A QUIC connect with no descriptor left ends as [QuicSocketFault.DescriptorsExhausted] with the limit, not as
 * `NoUsablePath` or `OpenRefused(Unmapped)`. The limit is lowered in this process, so `EMFILE` is forced whatever the
 * runner's `ulimit -n`. In a one-process test binary an earlier test's connection can still be torn down (Network.framework
 * closes on its own queue), freeing a number the connect then takes; so every free number is filled right before each
 * try, and the assertion is on the first try that found the table full.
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
                assertIs<QuicConnect.Connected<Unit>>(connectQuicOnCore(peer, coreTestOptions, TransportConfig.Default, TIMEOUT) { })
                val (limit, connect) =
                    atDescriptorLimit(spare = 0) { limit ->
                        val fillers = mutableListOf<Int>()
                        var late = 0
                        try {
                            repeat(MAX_LATE_HOLES) {
                                fillFreeDescriptors(fillers)
                                val attempt = connectQuicOnCore(peer, coreTestOptions, TransportConfig.Default, TIMEOUT) { }
                                // A connect that succeeded took a number an earlier test's teardown freed after the fill:
                                // the table was not full. Fill again and retry; those pending closes are finite.
                                if (attempt is QuicConnect.Connected<*>) late++ else return@atDescriptorLimit limit to attempt
                            }
                            fail("$MAX_LATE_HOLES connects at the limit each found a descriptor freed after the table was filled ($late)")
                        } finally {
                            fillers.forEach { close(it) }
                        }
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

    /** Takes every free descriptor number under the limit, so the next one any code opens fails with `EMFILE`. */
    private fun fillFreeDescriptors(into: MutableList<Int>) {
        while (true) {
            val fd = dup(0)
            if (fd < 0) return
            into += fd
        }
    }

    private companion object {
        const val MAX_LATE_HOLES = 64
        const val LOOPBACK = "127.0.0.1"
        val TIMEOUT = 10.seconds
    }
}
