package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.network.NetworkState
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.core.path.PathNews
import kotlinx.coroutines.CoroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The platform says something of its network while a client's path is silent, without naming another state, as phones do when a dead
 * link comes back: the path is probed for it at once, and seldom enough. Real core and feed, virtual time.
 */
class NewsWhileSilentTests {
    @Test
    fun aPathThatIsBackAsThePlatformSpeaksAnswersOneRoundTripLater() =
        silent { run ->
            run.pair.runFor(40.seconds)
            run.pair.defaultDark = false
            run.monitor.saysTheSame()
            val from = run.pair.now()
            run.pair.runUntil(within = 60.seconds) { run.answers() }
            val took = run.pair.now() - from
            println("[news] a path 40 s dead answers ${took / 1_000_000} ms after the platform's word")
            assertTrue(took <= ROUND_TRIP.inWholeNanoseconds, "${took / 1_000_000} ms")
        }

    /** The word comes 160 ms before the path carries: that probe is lost, and the next word's is asked for as soon as it may be. */
    @Test
    fun aWordWithinTheTwoSecondsIsProbedForAtTheirEnd() =
        silent { run ->
            run.pair.runFor(40.seconds)
            run.monitor.saysTheSame()
            run.pair.runFor(160.milliseconds)
            run.pair.defaultDark = false
            run.monitor.saysTheSame()
            val from = run.pair.now()
            run.pair.runUntil(within = 60.seconds) { run.answers() }
            val took = run.pair.now() - from
            assertTrue(took <= 1_840.milliseconds.inWholeNanoseconds + ROUND_TRIP.inWholeNanoseconds, "${took / 1_000_000} ms")
        }

    @Test
    fun aPlatformThatSpeaksAllTheTimeHasThePathProbedEveryTwoSeconds() =
        silent { run ->
            repeat(100) {
                run.monitor.saysTheSame()
                run.pair.runFor(100.milliseconds)
            }
            assertTrue(probes(run) in 5..6, "${probes(run)} probes in 10 s")
        }

    /** Nothing is owed once the path answers, nor asked while there is no network. */
    @Test
    fun aPathThatAnswersOrHasNoNetworkIsNotProbedForNews() {
        onDefault { run ->
            run.pair.runFor(3.seconds)
            repeat(20) {
                run.monitor.saysTheSame()
                run.pair.runFor(100.milliseconds)
            }
            assertEquals(0, probes(run))
        }
        silent { run ->
            run.monitor.state.value = NetworkState.Offline
            repeat(50) {
                run.monitor.saysTheSame()
                run.pair.runFor(100.milliseconds)
            }
            assertEquals(0, probes(run))
        }
    }

    private suspend fun CoroutineScope.probes(run: StandbyRun): Int = run.pair.marks(this).count { it == "News" }

    private fun StandbyRun.answers(): Boolean =
        pair.client.parts.news
            .read() is PathNews.Answering

    private fun silent(body: suspend CoroutineScope.(StandbyRun) -> Unit) =
        onDefault { run ->
            run.pair.runFor(3.seconds)
            run.pair.defaultDark = true
            run.pair.runUntil(within = 10.seconds) { !run.answers() }
            run.pair.runFor(4.seconds)
            assertIs<PathNews.Silent>(
                run.pair.client.parts.news
                    .read(),
            )
            body(run)
        }

    private fun onDefault(body: suspend CoroutineScope.(StandbyRun) -> Unit) =
        standbyRun(
            STANDBY_OPTIONS
                .withStandbyLink(StandbyLink.DefaultLinkOnly)
                .withIdleTimeout((IdleTimeout.After.of(120.seconds) as IdleTimeout.After.Made.Ok).timeout),
            attached = false,
            body = body,
        )

    private companion object {
        /** The pair's round trip of 60 ms, and the passes around it. */
        val ROUND_TRIP = 80.milliseconds
    }
}
