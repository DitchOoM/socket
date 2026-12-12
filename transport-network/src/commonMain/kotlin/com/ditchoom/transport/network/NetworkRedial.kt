@file:OptIn(ExperimentalSansIoApi::class, ExperimentalAtomicApi::class)

package com.ditchoom.transport.network

import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkMonitor
import com.ditchoom.network.NetworkState
import com.ditchoom.network.canRouteOffLink
import com.ditchoom.network.networkId
import com.ditchoom.sansio.Clock
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.LaneWake
import com.ditchoom.sansio.Nanos
import com.ditchoom.sansio.Redial
import com.ditchoom.sansio.Watch
import com.ditchoom.sansio.tell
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

    /**
     * What a session's last wait saw when it ended, its [Redial.note]: the next one compares with it, so a change during a
     * dial is not lost. Each session's own, so that every one that waits on this transport hears a change.
     */
    private class Seen(
        val id: NetworkId,
        val routable: Boolean,
    )

    private val slot = AtomicReference<Slot>(Slot.Unasked)

    /** The state last told as [NetworkChanged]: each wait hears the monitor's current state again, told only if it changed. */
    private val lastTold = AtomicReference<NetworkState>(NetworkState.Unknown)

    private fun told(
        state: NetworkState,
        watch: Watch,
    ) {
        if (watch !is Watch.On) return
        val before = lastTold.load()
        if (before != state && lastTold.compareAndSet(before, state)) watch.tell { NetworkChanged(state) }
    }

    /** Waits until [until] on [clock], or until [redial] rings; tells [redial] what the network does meanwhile. */
    suspend fun idle(
        clock: Clock,
        until: Nanos,
        redial: Redial,
        watch: Watch,
    ) {
        val monitor = monitor()
        if (monitor == null) {
            ringOrSleep(clock, until, redial)
            return
        }
        coroutineScope {
            val watcher =
                launch(start = CoroutineStart.UNDISPATCHED) {
                    monitor.state.collect {
                        told(it, watch)
                        listen(it, redial)
                    }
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
        val before = redial.note
        redial.note = Seen(id, routable)
        if (!routable) {
            redial.offline()
            return
        }
        // Worth trying: the route came back since the baseline, or the network is another one.
        if (before is Seen && (!before.routable || before.id != id)) redial.dialNow()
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
