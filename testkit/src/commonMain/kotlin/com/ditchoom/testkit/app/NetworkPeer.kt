@file:OptIn(ExperimentalSansIoApi::class)

package com.ditchoom.testkit.app

import com.ditchoom.network.NetworkState
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.ReadBack
import com.ditchoom.testkit.networkMonitorScriptFromTrace
import com.ditchoom.transport.network.NetworkRecordings
import com.ditchoom.transport.network.NetworkWire
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * The recorded network of an app, for `appReplayTest`: each state the app's network monitor told when the file was recorded
 * (Wi-Fi to cellular, offline, back) is told by the test network's monitor ([com.ditchoom.testkit.net.FakeNetwork.monitor]) at the time it
 * was, on the same virtual clock as the calls of the other peers, so a change plays in order with them.
 *
 * A recorded network change is a hint: it tells the monitor and ends nothing. A connection that was lost then ends where its own
 * recording says so (`TcpPeer` plays the loss), and an app that waits to dial again hears the change and dials sooner.
 *
 * ```
 * @Test fun theAppMovesToCellular() = appReplayTest(file, TcpPeer.Default, NetworkPeer.Default) { ... }
 * ```
 */
@ExperimentalSansIoApi
class NetworkPeer private constructor() : AppPeer {
    override fun plays(protocol: String): Boolean = protocol == NetworkWire.PROTOCOL

    override fun start(
        file: ReadBack.Replayable,
        run: AppReplay,
    ) {
        val script = networkMonitorScriptFromTrace(NetworkRecordings.eventsOf(file.recorder.recording()))
        run.net.announce(script.initialState)
        if (script.transitions.isEmpty()) return
        run.backgroundScope.launch {
            var elapsed = Duration.ZERO
            for (transition in script.transitions) {
                val wait = transition.at - elapsed
                if (wait > Duration.ZERO) delay(wait)
                elapsed = maxOf(elapsed, transition.at)
                run.net.announce(transition.state)
            }
        }
    }

    override fun toString(): String = "NetworkPeer"

    companion object {
        /** Tells the recorded states at the recorded times. */
        val Default: NetworkPeer = NetworkPeer()
    }
}
