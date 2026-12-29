package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.buffer.bytes
import com.ditchoom.buffer.pool.BufferPool
import com.ditchoom.network.InternetAccess
import com.ditchoom.network.NetworkState
import com.ditchoom.network.StandbyLink
import com.ditchoom.quic.IdleTimeout
import com.ditchoom.quic.quiche.RouteSource
import com.ditchoom.quic.quiche.core.testing.peerKeyOf
import com.ditchoom.quic.quiche.core.testing.withLo
import com.ditchoom.quic.quiche.withPort
import com.ditchoom.testkit.net.Carriage
import com.ditchoom.testkit.net.PhoneNetwork
import com.ditchoom.testkit.net.RouteBounds
import com.ditchoom.testkit.net.RouteScenario
import com.ditchoom.testkit.net.ScenarioEnd
import com.ditchoom.testkit.net.SystemSays
import com.ditchoom.testkit.net.TwoNetworks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The table of what a phone's networks do ([RouteScenario]), over QUIC: a whole client and server on virtual time. */
class RouteScenarioVirtualTests {
    @Test
    fun everyLineOfTheTableHoldsForQuic() {
        val broken = ArrayList<String>()
        for (scenario in RouteScenario.entries) {
            standbyRun(OPTIONS, attached = false) { run ->
                val phone = QuicPhone(run, this)
                try {
                    scenario.run(phone, BOUNDS)
                } catch (e: AssertionError) {
                    broken += "${e.message}"
                } finally {
                    phone.sending.cancel()
                }
            }
        }
        if (broken.isNotEmpty()) throw AssertionError(broken.joinToString("\n"))
    }

    private class QuicPhone(
        private val run: StandbyRun,
        private val scope: CoroutineScope,
    ) : TwoNetworks {
        /** What the peer sends on its own, once it does. */
        val sending = Job()

        init {
            run.standby.onHold = { run.standby.attach() }
        }

        override fun becomes(
            network: PhoneNetwork,
            carriage: Carriage,
        ) {
            val on = hostOf(network)
            run.pair.darkNetworks -= on
            run.pair.muteNetworks -= on
            when (carriage) {
                Carriage.Both -> Unit
                Carriage.Nothing -> run.pair.darkNetworks += on
                Carriage.OnlyInward -> run.pair.muteNetworks += on
            }
        }

        override fun says(what: SystemSays) {
            when (what) {
                is SystemSays.NoNetwork -> run.monitor.state.value = NetworkState.Offline
                is SystemSays.Uses -> {
                    run.route = RouteSource.Resolved(if (what.network == PhoneNetwork.Wifi) LOCALHOST_ADDRESS else MOBILE_ADDRESS)
                    run.pair.unpinnedHost = hostOf(what.network)
                    val network = if (what.network == PhoneNetwork.Wifi) STANDBY_WIFI else STANDBY_CELLULAR
                    run.monitor.state.value = NetworkState.Routable(network, InternetAccess.Observed.Confirmed)
                }
            }
        }

        override fun peerSendsOnItsOwn() {
            scope.launch(sending) {
                val stream = run.served.await().openStream()
                while (true) {
                    val line = BufferPool.io.allocate(LINE.bytes)
                    repeat(LINE) { line.writeByte(it.toByte()) }
                    line.resetForRead()
                    stream.writeAvailableAndFree(line, 1.seconds)
                    run.pair.feedTimer.until(run.pair.feedTimer.now() + PUSH_EVERY.inWholeNanoseconds)
                }
            }
        }

        /** A QUIC server does not move. What it has of it: a NAT that gives the client another address. */
        override fun peerMoves() {
            run.pair.natSees = { it.withLo(NAT_ADDRESS) }
        }

        override suspend fun runFor(time: Duration) = run.pair.runFor(time)

        override suspend fun processStops(time: Duration) = run.pair.stall(time)

        override val carries: PhoneNetwork
            get() = if (run.carried.local.withPort(0) == hostOf(PhoneNetwork.Mobile)) PhoneNetwork.Mobile else PhoneNetwork.Wifi
        override val answers: Int get() = run.answers
        override val tries: Int get() = run.pair.pins.size
        override val mobileAsked: Int get() = run.standby.holds
        override val mobileGivenBack: Int get() = run.standby.releases
        override val end: ScenarioEnd
            get() =
                when (
                    val end =
                        run.pair.client.connection
                            .end()
                ) {
                    is EdgeEnd.Open -> ScenarioEnd.Open
                    is EdgeEnd.Ended -> ScenarioEnd.Over("$end")
                }

        private fun hostOf(network: PhoneNetwork) =
            when (network) {
                PhoneNetwork.Wifi -> peerKeyOf(LOCALHOST_ADDRESS, 0)
                PhoneNetwork.Mobile -> peerKeyOf(MOBILE_ADDRESS, 0)
            }
    }

    private companion object {
        /** The rig's own standby link is there too. */
        const val MOBILE_ADDRESS = "127.0.0.3"
        const val NAT_ADDRESS = 0x7F000040L
        const val LINE = 11
        val PUSH_EVERY = 200.milliseconds
        val OPTIONS =
            STANDBY_OPTIONS
                .withStandbyLink(StandbyLink.OnDemand)
                .withIdleTimeout((IdleTimeout.After.of(1.minutes) as IdleTimeout.After.Made.Ok).timeout)
        val BOUNDS =
            RouteBounds(
                leaves = 2.seconds,
                leavesOneWay = 10.seconds,
                returns = 5.seconds,
                answersAgain = 2.seconds,
                triesInFiftyFlaps = 150,
            )
    }
}
