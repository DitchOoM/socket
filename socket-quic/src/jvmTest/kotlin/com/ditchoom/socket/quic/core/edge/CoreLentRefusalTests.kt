@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.buffer.flow.ExperimentalDatagramApi
import com.ditchoom.socket.IpFamily
import com.ditchoom.socket.ResolvedAddress
import com.ditchoom.socket.quic.MigrationPolicy
import com.ditchoom.socket.quic.PinnedRadioRefusal
import com.ditchoom.socket.quic.QuicConnect
import com.ditchoom.socket.quic.QuicEndpoint
import com.ditchoom.socket.quic.QuicRefusal
import com.ditchoom.socket.quic.connectQuicOnCore
import com.ditchoom.socket.quic.network
import com.ditchoom.socket.testkit.flight.recordedBlocking
import com.ditchoom.socket.transport.NetworkKind
import com.ditchoom.socket.udp.UdpSocket
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * A connect over a lent channel whose options cannot be honoured is refused before anything of the runtime loads: it
 * never reaches the setup lane, so a lane held by a blocking step does not delay the refusal, and the channel stays free.
 */
class CoreLentRefusalTests {
    @Test
    fun aLentConnectWithRefusedOptionsIsRefusedWithoutReachingTheLane() =
        recordedBlocking {
            val channel = UdpSocket.bind(LENT_LOOPBACK, 0, bufferFactory = BufferFactory.network())
            try {
                // The desktop JVM pins no radio: the verdict refuses the pin.
                val pinned = coreTestOptions.copy(migration = MigrationPolicy.Pinned(NetworkKind.Wifi))
                val at = QuicEndpoint(ResolvedAddress(LENT_LOOPBACK, IpFamily.V4), UNUSED_PORT)
                withLaneHeld {
                    val started = TimeSource.Monotonic.markNow()
                    val connect = withTimeout(HANG_GUARD) { connectQuicOnCore(channel, at, "localhost", pinned, TIMEOUT) }
                    val took = started.elapsedNow()
                    assertEquals<QuicRefusal>(
                        QuicRefusal.Platform.RadioNotPinnable(NetworkKind.Wifi, PinnedRadioRefusal.EngineCannotPin),
                        assertIs<QuicConnect.Refused>(connect).refusal,
                    )
                    assertTrue(took < SLACK, "the refusal waited for nothing, the held lane least of all: it took $took")
                }
                assertTrue(claimable(channel), "the refused connect left the channel free")
            } finally {
                channel.close()
            }
        }

    private companion object {
        const val UNUSED_PORT = 9
        val TIMEOUT = 2.seconds
        val HANG_GUARD = 20.seconds
        val SLACK = 1.seconds
    }
}
