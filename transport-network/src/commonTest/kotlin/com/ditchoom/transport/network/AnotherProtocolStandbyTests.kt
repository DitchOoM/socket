@file:OptIn(ExperimentalSansIoApi::class, ExperimentalCoroutinesApi::class)

package com.ditchoom.transport.network

import com.ditchoom.address.AroundVpn
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkKind
import com.ditchoom.network.NetworkState
import com.ditchoom.network.StandbyLink
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Nanos
import com.ditchoom.transport.NetworkPin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/**
 * A protocol of another kind than QUIC asks for the mobile network as QUIC does: a call in the manner of ICE, which checks each of its paths twice
 * a second, moves to whichever answers and has no migration of its own. On virtual time.
 */
class AnotherProtocolStandbyTests {
    @Test
    fun aDeadWifiIsLeftForMobileAndMobileIsGivenBack() =
        runTest {
            val world = World(this)
            val call = world.call()
            delay(1.minutes)
            assertEquals(0, world.radios.claimed.size, "claimed while Wi-Fi answered")

            world.answering -= WIFI
            delay(1.seconds)
            assertEquals(listOf<NetworkKind.Radio>(NetworkKind.Cellular), world.radios.claimed)
            delay(1.seconds)
            world.answering += MOBILE
            world.radios.attach()
            delay(1.seconds)
            assertEquals<NetworkId>(MOBILE, call.carrying)
            assertEquals(listOf<NetworkPin>(NetworkPin.Handle(2)), call.opened)
            // Mobile carries: the claim's limit is over long since.
            delay(5.minutes)
            assertEquals(0, world.radios.released)

            world.answering += WIFI
            delay(1.seconds)
            assertEquals<NetworkId>(WIFI, call.carrying)
            assertEquals(1, world.radios.released)
            call.hangUp()
            assertEquals(1, world.radios.released)
        }

    /** No mobile comes, and Wi-Fi stays dead: the radio is asked for 30 s, once, and the claim's own timer ends it. */
    @Test
    fun aClaimThatBringsNothingEndsAfterThirtySeconds() =
        runTest {
            val world = World(this)
            val call = world.call()
            world.answering -= WIFI
            delay(CLAIM_LIMIT)
            assertEquals(0, world.radios.released)
            delay(2.seconds)
            assertEquals(1, world.radios.released)
            delay(10.minutes)
            assertEquals(1, world.radios.claimed.size)
            call.hangUp()
        }

    /** A Wi-Fi that only stops for a moment now and then: ten calls together turn the radio on as seldom as one. */
    @Test
    fun manyCallsShareOnePace() =
        runTest {
            val world = World(this)
            val calls = List(10) { world.call() }
            repeat(60) {
                world.answering -= WIFI
                delay(1.seconds)
                world.answering += WIFI
                delay(59.seconds)
            }
            // Six of the 60 stops, ten calls at each: after needless claims the next one waits 1, 2, 4, 8, 16 and 30 minutes.
            assertEquals(60, world.radios.claimed.size)
            assertEquals(world.radios.claimed.size, world.radios.released)
            for (call in calls) call.hangUp()
        }

    private class World(
        val scope: TestScope,
    ) {
        val radios = FakeRadios()
        val answering = hashSetOf<NetworkId>(WIFI)

        val clock =
            object : Clock {
                override fun now() = Nanos(scope.currentTime.milliseconds.inWholeNanoseconds)

                override suspend fun sleepUntil(time: Nanos) = delay((time.raw - now().raw).nanoseconds)
            }

        fun call() = Call(this)
    }

    /** One path of a call, over the network [on]. */
    private class CheckedPath(
        val on: NetworkId,
        var answered: Duration,
    )

    private class Call(
        private val world: World,
    ) {
        private val home = CheckedPath(WIFI, now())
        private var beside: Beside = Beside.Nothing
        private var stops = 0L
        private var giveUps = 0L
        private var answers: PathAnswers = PathAnswers.InTime
        val opened = ArrayList<NetworkPin>()
        var carrying: NetworkId = WIFI
            private set

        private sealed interface Beside {
            data object Nothing : Beside

            class Mobile(
                val path: CheckedPath,
            ) : Beside
        }

        private val claims =
            StandbyClaims(
                world.radios,
                HoldWatcherOn(world.scope.backgroundScope, world.clock) { look() },
                AroundVpn.Never,
                world.clock,
            ) {
                // Nothing of it lasts beyond this call, so it is finished as it is numbered.
                if (carrying == WIFI) beside = Beside.Nothing
                ++giveUps
            }.also { it.wants(StandbyLink.OnDemand) }

        private val checks =
            world.scope.backgroundScope.launch {
                while (true) {
                    delay(CHECKED_EVERY)
                    for (path in paths()) if (path.on in world.answering) path.answered = now()
                    look()
                }
            }

        fun hangUp() {
            checks.cancel()
            claims.release()
        }

        /** Every wake comes here: a check's answer or silence, the claimed network, the end of the wait for it. */
        private fun look() {
            judge()
            claims.ask(facts())
            when (val now = claims.attached(facts())) {
                is StandbyNow.Unattached -> Unit
                is StandbyNow.Attached ->
                    if (beside is Beside.Nothing) {
                        opened += now.pin
                        beside = Beside.Mobile(CheckedPath(now.network, Duration.ZERO))
                    }
            }
            // Wi-Fi answers: what is open beside it is wanted no more.
            if (answers is PathAnswers.InTime && carrying == WIFI) beside = Beside.Nothing
            claims.settle(facts())
        }

        /** The call's own rule for its path: home if it answers, else the other if that does. */
        private fun judge() {
            val best = paths().firstOrNull { it.silence() < CHECKED_EVERY * 2 }
            if (best != null) carrying = best.on
            val silence = paths().first { it.on == carrying }.silence()
            val stopped = answers !is PathAnswers.InTime
            answers =
                if (silence < CHECKED_EVERY * 2) {
                    PathAnswers.InTime
                } else {
                    if (!stopped) stops++
                    if (silence < SILENT_AFTER) PathAnswers.Late(stops) else PathAnswers.Silent(stops)
                }
        }

        private fun paths(): List<CheckedPath> =
            when (val b = beside) {
                is Beside.Nothing -> listOf(home)
                is Beside.Mobile -> listOf(home, b.path)
            }

        private fun facts(): StandbyFacts {
            val mobile =
                when {
                    carrying == MOBILE -> RadioUse.Carries
                    beside is Beside.Mobile -> RadioUse.Beside
                    else -> RadioUse.None
                }
            val route = defaultRouteOf(NetworkState.Routable(WIFI, InternetAccess.Observed.Confirmed))
            return StandbyFacts(answers, route, carrying, mobile, RadioUse.None, giveUps)
        }

        private fun CheckedPath.silence(): Duration = now() - answered

        private fun now(): Duration = world.scope.currentTime.milliseconds
    }

    private companion object {
        val WIFI = NetworkId.Link(NetworkKind.Wifi, 1)
        val MOBILE = NetworkId.Link(NetworkKind.Cellular, 2)
        val CHECKED_EVERY = 500.milliseconds
        val SILENT_AFTER = 2.seconds
    }
}
