@file:OptIn(com.ditchoom.transport.ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.io.Clocks
import com.ditchoom.quic.DatagramOptions
import com.ditchoom.quic.DatagramSupport
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.QuicClientOptions
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.forServer
import com.ditchoom.quic.quiche.AddressTokenMemory
import com.ditchoom.quic.quiche.core.conn.ClientTokens
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.edge.coreTestOptions
import com.ditchoom.quic.quiche.core.edge.echoOver
import com.ditchoom.quic.quiche.core.edge.openStream
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/** Retry and NEW_TOKEN address validation with datagrams on or off at either end: every connect completes. */
class CoreRetryDatagramsTests {
    @get:org.junit.Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    private val loops = LoopSet(2, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    private fun options(on: Boolean): QuicClientOptions =
        coreTestOptions
            .withDatagrams(if (on) DatagramSupport.Enabled(DatagramOptions.Default) else DatagramSupport.Disabled)
            .withIdleTimeout((IdleTimeout.After.of(30.seconds) as IdleTimeout.After.Made.Ok).timeout)

    private fun retried(
        serverDatagrams: Boolean,
        clientDatagrams: Boolean,
        future: FutureTokens,
    ) = recordedBlocking {
        val memory = AddressTokenMemory(Clocks.System)
        val config = ServerConfig(addressValidation = AddressValidation.Retry(), futureTokens = future, clocks = realClock.clocks)
        withCoreEchoServer(realClock, config, options = options(serverDatagrams).forServer()) { server ->
            repeat(2) {
                val client =
                    connectCore(
                        realClock,
                        server.port,
                        loops = loops,
                        options = options(clientDatagrams),
                        tokens = ClientTokens.Kept(memory),
                    )
                try {
                    val payload = Random(it).nextBytes(2_048)
                    assertContentEquals(payload, echoOver(client.connection.openStream(), payload))
                } finally {
                    client.connection.close(QuicError.NoError)
                }
            }
            assertEquals(2L, server.counts.accepted)
        }
    }

    @Test fun retryServerOffClientOff() = retried(false, false, FutureTokens.NotIssued)

    @Test fun retryServerOffClientOn() = retried(false, true, FutureTokens.NotIssued)

    @Test fun retryServerOnClientOff() = retried(true, false, FutureTokens.NotIssued)

    @Test fun retryServerOnClientOn() = retried(true, true, FutureTokens.NotIssued)

    @Test fun retryAndNewTokenServerOffClientOff() = retried(false, false, FutureTokens.Issued())

    @Test fun retryAndNewTokenServerOnClientOff() = retried(true, false, FutureTokens.Issued())

    @Test fun retryAndNewTokenServerOnClientOn() = retried(true, true, FutureTokens.Issued())
}
