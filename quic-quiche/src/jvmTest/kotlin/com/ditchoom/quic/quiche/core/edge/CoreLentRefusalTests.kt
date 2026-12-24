@file:OptIn(ExperimentalDatagramApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.BindTo
import com.ditchoom.address.Host
import com.ditchoom.address.IpAddress
import com.ditchoom.address.LocalPort
import com.ditchoom.address.Port
import com.ditchoom.address.SocketAddress
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.MigrationPolicy
import com.ditchoom.quic.PinnedRadioRefusal
import com.ditchoom.quic.QuicConnect
import com.ditchoom.quic.QuicRefusal
import com.ditchoom.quic.quiche.connectQuicOnCore
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.ExperimentalDatagramApi
import com.ditchoom.udp.UdpSocket
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A connect over a lent channel whose options cannot be honoured is refused before anything of the runtime loads: it
 * never reaches the setup lane, so a lane held by a blocking step does not delay the refusal (the lane is let go only once the refusal came), and the channel stays free.
 */
class CoreLentRefusalTests {
    @Test
    fun aLentConnectWithRefusedOptionsIsRefusedWithoutReachingTheLane() =
        recordedBlocking {
            val channel = UdpSocket.bind(BindTo.at(IpAddress(LENT_LOOPBACK), LocalPort.Ephemeral), bufferFactory = leakedMemory())
            try {
                // The desktop JVM pins no radio: the verdict refuses the pin.
                val pinned = coreTestOptions.withMigration(MigrationPolicy.Pinned(NetworkKind.Wifi))
                val at = SocketAddress(IpAddress(LENT_LOOPBACK), Port(UNUSED_PORT))
                withLaneHeld {
                    val connect =
                        withTimeout(
                            HANG_GUARD,
                        ) { connectQuicOnCore(channel, at, Host("localhost"), pinned, TIMEOUT, realClock.clocks, memory = leakedMemory()) }
                    assertEquals<QuicRefusal>(
                        QuicRefusal.Platform.RadioNotPinnable(NetworkKind.Wifi, PinnedRadioRefusal.EngineCannotPin),
                        assertIs<QuicConnect.Refused>(connect).refusal,
                    )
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
    }
}
