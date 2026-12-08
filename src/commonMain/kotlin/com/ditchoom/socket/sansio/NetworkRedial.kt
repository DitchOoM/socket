@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.socket.sansio

import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.socket.NetworkMonitor
import com.ditchoom.socket.NetworkState
import com.ditchoom.socket.canRouteOffLink
import com.ditchoom.socket.networkId
import com.ditchoom.socket.transport.NetworkId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Where a socket transport hears about the network while its session waits to dial again: the monitor, read only while
 * waiting, so a session that never redials never starts one. The default is the process-shared monitor, which no session
 * closes. A monitor that cannot be had (Android without `ACCESS_NETWORK_STATE`, say) or [NetworkMonitor.AlwaysAvailable]
 * means a plain backoff, never an error.
 */
internal class NetworkRedial(
    private val source: suspend () -> NetworkMonitor,
) {
    private sealed interface Slot {
        object Unasked : Slot

        class Ready(
            val monitor: NetworkMonitor,
        ) : Slot

        /** No monitor to listen to: the plain backoff. */
        object Deaf : Slot
    }

    /** What the last wait saw when it ended: the next one compares with it, so a change during a dial is not lost. */
    private sealed interface Seen {
        object Nothing : Seen

        class Network(
            val id: NetworkId,
            val routable: Boolean,
        ) : Seen
    }

    private val slot = AtomicReference<Slot>(Slot.Unasked)
    private val last = AtomicReference<Seen>(Seen.Nothing)

    /** Waits until [until] on [clock], or until [redial] rings; tells [redial] what the network does meanwhile. */
    suspend fun idle(
        clock: Clock,
        until: Nanos,
        redial: Redial,
    ) {
        val monitor = monitor()
        if (monitor == null) {
            ringOrSleep(clock, until, redial)
            return
        }
        coroutineScope {
            val watcher =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    monitor.state.collect { listen(it, redial) }
                }
            try {
                ringOrSleep(clock, until, redial)
            } finally {
                watcher.cancel()
            }
        }
    }

    private suspend fun monitor(): NetworkMonitor? =
        when (val s = slot.load()) {
            is Slot.Ready -> s.monitor
            Slot.Deaf -> null
            Slot.Unasked ->
                try {
                    val m = source()
                    if (m === NetworkMonitor.AlwaysAvailable) {
                        slot.store(Slot.Deaf)
                        null
                    } else {
                        slot.store(Slot.Ready(m))
                        m
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // No monitor to be had (a permission the app removed, a platform with none): a hint is optional.
                    slot.store(Slot.Deaf)
                    null
                }
        }

    private fun listen(
        state: NetworkState,
        redial: Redial,
    ) {
        // Not yet known is no news: neither a route nor the lack of one.
        if (state == NetworkState.Unknown) return
        val id = state.networkId
        val routable = state.canRouteOffLink
        val before = last.load()
        last.store(Seen.Network(id, routable))
        if (!routable) {
            redial.offline()
            return
        }
        // Worth trying: the route came back since the baseline, or the network is another one.
        if (before is Seen.Network && (!before.routable || before.id != id)) redial.dialNow()
    }

    /** Returns at [until], or at once when [redial] rang before or while sleeping. */
    private suspend fun ringOrSleep(
        clock: Clock,
        until: Nanos,
        redial: Redial,
    ) {
        val rang = Channel<Unit>(Channel.CONFLATED)
        if (!redial.arm(LaneWake { rang.trySend(Unit) })) return
        try {
            coroutineScope {
                val sleeper = launch { clock.sleepUntil(until) }
                select<Unit> {
                    sleeper.onJoin { }
                    rang.onReceive { }
                }
                sleeper.cancel()
            }
        } finally {
            redial.disarm()
        }
    }
}
