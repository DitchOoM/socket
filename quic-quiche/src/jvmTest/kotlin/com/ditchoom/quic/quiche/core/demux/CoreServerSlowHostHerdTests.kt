package com.ditchoom.quic.quiche.core.demux

import com.ditchoom.quic.QuicCloseException
import com.ditchoom.quic.QuicConnectionEnd
import com.ditchoom.quic.QuicError
import com.ditchoom.quic.QuicPreSendHold
import com.ditchoom.quic.quiche.core.edge.connectCore
import com.ditchoom.quic.quiche.core.loop.LoopSet
import com.ditchoom.quic.quiche.core.testing.HandClock
import com.ditchoom.quic.quiche.core.testing.RealClock
import com.ditchoom.quic.quiche.core.testing.RealTime
import com.ditchoom.quic.quiche.core.testing.testNetStack
import com.ditchoom.testkit.flight.recordedBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val realClock = RealClock(RealTime.LoopbackSocket)

/**
 * The 1,024-connection herd on a host as slow as API 29's emulator was in CI run 47107028123, made on a fast machine: the
 * setup lane, which takes the connects one at a time, spends 12 ms on each (about 720 setups in that run's 10 s), so the
 * last setup ends at least 12.3 s after the first connect began. The 12 ms are spent on a clock the connects' deadlines read,
 * which passes only as setups spend it: the deadlines pass after the same number of setups on a machine at any load (counted
 * on the real clock, a busy machine took 60 ms a setup and 477 of 1,024 connected within 30 s). JVM only: an emulator is that
 * slow host already.
 */
class CoreServerSlowHostHerdTests {
    @get:org.junit.Rule
    val noLeak: org.junit.rules.TestRule = NoServerLoopLeft()

    /** Client loops of this class's own, so connections it leaves ending never share a thread with another test's. */
    private val loops = LoopSet(2, clock = realClock, stack = testNetStack)

    @AfterTest
    fun closeLoops() = loops.close()

    /** Every connect completes and echoes and the server drops no Initial: the connects only wait their turn. */
    @Test
    fun aThousandAndTwentyFourConnectsWhoseSetupsTakeTwelveSecondsInAllEveryOneConnects() =
        HandClock().let { clock -> echoHerd(HERD, loops, setup = SetupWork.Counted(clock, SETUP_COST)) }

    /**
     * The same herd bounded at 10 s, the bound it failed at before: 833 setups of 12 ms fit in 10 s, so the rest of the
     * connects are still on the setup lane at their deadline. Each of those ends as [QuicConnectionEnd.Lifecycle.NeverSent],
     * held by the lane, not as a handshake timeout; a connect whose setup finished may still time out its handshake.
     */
    @Test
    fun theConnectsOfAHerdTheSetupLaneNeverReachedByTheirDeadlineEndAsNeverSent() =
        recordedBlocking {
            val setup = SetupWork.Counted(HandClock(), SETUP_COST)
            withCoreEchoServer(realClock) { server ->
                val ends =
                    (0 until HERD)
                        .map {
                            async(Dispatchers.Default) {
                                try {
                                    val client =
                                        connectCore(
                                            realClock,
                                            server.port,
                                            loops = loops,
                                            timeout = BOUND,
                                            clocks = setup.clocks,
                                            routeSource = { route ->
                                                setup.spend()
                                                route.routeSourceAddress()
                                            },
                                        )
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
                // The lane served its queue in turn until the bound passed: the setups that ran fill the bound, and every connect
                // whose setup never ran is a never-sent end. A setup or two may run as the bound passes, while its caller is woken.
                val ran = setup.spent
                val fitting = (BOUND / SETUP_COST).toLong()
                assertTrue(ran >= fitting, "$ran setups ran, the lane served its queue until the bound: at least $fitting")
                assertTrue(
                    neverSent.size >= HERD - ran,
                    "${neverSent.size} of ${failed.size} failed connects ended never-sent, at least ${HERD - ran} had to: " +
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
