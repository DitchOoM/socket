package com.ditchoom.socket.quic.core.demux

import com.ditchoom.socket.quic.QuicCloseException
import com.ditchoom.socket.quic.QuicConnectionEnd
import com.ditchoom.socket.quic.QuicError
import com.ditchoom.socket.quic.QuicPreSendHold
import com.ditchoom.socket.quic.core.edge.connectCore
import com.ditchoom.socket.quic.core.loop.LoopSet
import com.ditchoom.socket.quic.core.testing.testNetStack
import com.ditchoom.socket.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The 1,024-connection herd on a host as slow as API 29's emulator was in CI run 47107028123, made on a fast machine: the
 * setup lane, which takes the connects one at a time, spends 12 ms on each (about 720 setups in that run's 10 s), so the
 * last setup ends at least 12.3 s after the first connect began. JVM only: an emulator is that slow host already.
 */
class CoreServerSlowHostHerdTests {
    @get:org.junit.Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    /** Client loops of this class's own, so connections it leaves ending never share a thread with another test's. */
    private val loops = LoopSet(2, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /** Every connect completes and echoes and the server drops no Initial: the connects only wait their turn. */
    @Test
    fun aThousandAndTwentyFourConnectsWhoseSetupsTakeTwelveSecondsInAllEveryOneConnects() =
        echoHerd(1_024, loops, setupCost = 12.milliseconds)

    /**
     * The same herd bounded at 10 s, the bound it failed at before: at most 833 setups of 12 ms fit in 10 s, so at least
     * 191 connects are still on the setup lane at their deadline. Each of those ends as [QuicConnectionEnd.Lifecycle.NeverSent],
     * held by the lane, not as a handshake timeout; a connect whose setup finished may still time out its handshake.
     */
    @Test
    fun theConnectsOfAHerdTheSetupLaneNeverReachedByTheirDeadlineEndAsNeverSent() =
        recordedBlocking {
            withCoreEchoServer { server ->
                val ends =
                    (0 until HERD)
                        .map {
                            async(Dispatchers.Default) {
                                try {
                                    val client =
                                        connectCore(server.port, loops = loops, timeout = BOUND, routeSource = { route ->
                                            holdLane(SETUP_COST)
                                            route.routeSourceAddress()
                                        })
                                    client.connection.close(QuicError.NoError)
                                    Connected
                                } catch (ended: QuicCloseException) {
                                    ended.end
                                }
                            }
                        }.awaitAll()
                val failed = ends.filterIsInstance<QuicConnectionEnd>()
                val neverSent = failed.filterIsInstance<QuicConnectionEnd.Lifecycle.NeverSent>()
                val other = failed.filter { it !is QuicConnectionEnd.Lifecycle.NeverSent && it !is QuicConnectionEnd.TimedOut.Handshake }
                assertTrue(other.isEmpty(), "ends other than never-sent or a handshake timeout: ${other.take(5)}")
                assertTrue(
                    neverSent.all { it.held is QuicPreSendHold.SetupLane },
                    "never-sent ends not held by the setup lane: ${neverSent.filter { it.held !is QuicPreSendHold.SetupLane }.take(5)}",
                )
                val atLeast = HERD - (BOUND / SETUP_COST).toInt()
                assertTrue(
                    neverSent.size >= atLeast,
                    "${neverSent.size} of ${failed.size} failed connects ended never-sent, at least $atLeast had to: " +
                        "${failed.groupingBy { it::class.simpleName }.eachCount()}",
                )
            }
        }

    /** A connect that connected, among the ends of a herd. */
    private object Connected

    private companion object {
        const val HERD = 1_024
        val BOUND = 10.seconds
        val SETUP_COST = 12.milliseconds
    }
}
