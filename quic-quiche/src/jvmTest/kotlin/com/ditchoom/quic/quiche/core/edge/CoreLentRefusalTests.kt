@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.BufferFactory
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PinnedRadioRefusal
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicCandidate
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.network
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.transport.IpFamily
import com.ditchoom.transport.ResolvedAddress
import com.ditchoom.udp.UdpSocket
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
                val at = QuicCandidate(ResolvedAddress(LENT_LOOPBACK, IpFamily.V4), UNUSED_PORT)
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
