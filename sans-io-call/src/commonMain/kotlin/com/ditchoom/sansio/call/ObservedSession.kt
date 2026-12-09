package com.ditchoom.sansio.call

import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.ObserverLane
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Session
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * A [Session] whose [observer] sees every lifecycle change as a `SessionChanged`, delivered on [Dispatchers.Default],
 * never on the session's lane.
 *
 * ```
 * val states = SessionStates()
 * val session = Session(MqttMachines(), Limits.Default, Reconnect.Default, observer = log + states)
 * ```
 */
@ExperimentalSansIoApi
@Suppress("ktlint:standard:function-naming")
public fun Session(
    machines: MachineFactory,
    limits: Limits,
    reconnect: Reconnect,
    observer: Observer,
): Session = Session(machines, limits, reconnect, observer, DefaultDrains)

/** Drains on [Dispatchers.Default]; what an observer throws reaches that thread's uncaught route. */
@ExperimentalSansIoApi
private object DefaultDrains : DrainStart {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("observer"))

    override fun start(lane: ObserverLane) {
        scope.launch { lane.drain() }
    }
}
