package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.address.Host
import com.ditchoom.io.Deadline
import com.ditchoom.leakkit.leakedMemory
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.quic.quiche.core.conn.AccessGuard
import com.ditchoom.quic.quiche.core.conn.MismatchResponse
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.platformQuicheApi
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.quic.quiche.sim.SimNetworkMonitor
import com.ditchoom.testkit.flight.recordedBlocking
import com.ditchoom.transport.NetworkRefusal
import com.ditchoom.transport.TransportException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * A pinned connect whose radio never answers ends at the connect's one deadline as its radio not attached, every time:
 * the radio's wait keeps no timer of its own that could race it.
 */
class CorePinnedRadioDeadlineTests {
    private val loops = LoopSet(1, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    @Test
    fun aRadioThatNeverAnswersEndsTheConnectAtItsDeadlineEveryTime() =
        recordedBlocking {
            repeat(ROUNDS) { round ->
                val bounds = CopyOnWriteArrayList<Duration>()
                // As Android's request does: unanswered, it answers NotAttached once the bound it was given passes.
                val silent =
                    RadioSource.Pinnable(setOf(NetworkKind.Cellular)) {
                        RadioRequest(
                            answer = { bound ->
                                bounds += bound
                                delay(bound)
                                RadioAnswer.Unavailable(NetworkRefusal.NoneIsHere)
                            },
                            release = {},
                        )
                    }
                val ended = assertFailsWith<TransportException>("round $round") { withTimeout(HANG_GUARD) { connect(silent) } }
                assertEquals(NetworkRefusal.NoneIsHere, refusalOf(ended), "round $round")
                assertEquals(listOf(Duration.INFINITE), bounds.toList(), "round $round: the radio's wait has no bound of its own")
            }
        }

    private suspend fun connect(radios: RadioSource): CoreClient =
        withContext(Dispatchers.IO) {
            coreConnect(
                mismatch = MismatchResponse.Fail,
                host = Host(RIG_LOOPBACK),
                port = UNUSED_PORT,
                identity = Host("localhost"),
                options = coreTestOptions,
                factory = leakedMemory(),
                api = platformQuicheApi(),
                deadline = ConnectDeadline.after(TIMEOUT, realClock.clocks),
                readPolicy = Deadline.Within(TIMEOUT),
                writePolicy = Deadline.Within(TIMEOUT),
                loops = loops,
                flight = TEST_FLIGHT,
                access = AccessGuard.Unguarded,
                radios = radios,
                networks = only(NetworkKind.Cellular),
                reach = { PeerReach.OverANetwork },
                network = { SimNetworkMonitor.on(NetworkId.Link(NetworkKind.Wifi, 1L)) },
            )
        }

    private companion object {
        const val UNUSED_PORT = 9
        const val ROUNDS = 3
        val TIMEOUT = 1.seconds
        val HANG_GUARD = 20.seconds
    }
}
