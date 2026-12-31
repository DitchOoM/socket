package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.io.DescriptorExhaustion
import com.ditchoom.io.DescriptorLimit
import com.ditchoom.io.DescriptorTable
import com.ditchoom.leakkit.leaked
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicConnection
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicListener
import com.ditchoom.quic.QuicServe
import com.ditchoom.quic.QuicSocketFault
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.candidatesDial
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.platformTlsConfig
import com.ditchoom.quic.quiche.serveQuicOnCore
import com.ditchoom.testkit.atDescriptorLimit
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.TransportConfig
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
                assertIs<QuicServe.Serving<QuicListener<QuicConnection>>>(
                    serveQuicOnCore(
                        BindTo.at(IpAddress(LOOPBACK), LocalPort.Ephemeral),
                        platformTlsConfig(),
                        coreTestOptions.forServer(),
                        memory = leakedMemory(),
                    ),
                ).value
            val serving = launch { listener.serve { awaitEnd() } }
            try {
                val peer = candidatesDial(listOf(SocketAddress(IpAddress(LOOPBACK), Port(listener.port.number))), "localhost")
                // Warm: a first connect sets up what the core opens once per process (its loops, their pollers).
                assertIs<QuicConnect.Connected<Unit>>(
                    connectQuicOnCore(peer, coreTestOptions, TransportConfig.Default.leaked(), TIMEOUT) { },
                )
                val (limit, connect) =
                    atDescriptorLimit(spare = 0) { limit ->
                        val fillers = mutableListOf<Int>()
                        var late = 0
                        try {
                            repeat(MAX_LATE_HOLES) {
                                fillFreeDescriptors(fillers)
                                val attempt = connectQuicOnCore(peer, coreTestOptions, TransportConfig.Default.leaked(), TIMEOUT) { }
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
                listener.closeAll()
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
