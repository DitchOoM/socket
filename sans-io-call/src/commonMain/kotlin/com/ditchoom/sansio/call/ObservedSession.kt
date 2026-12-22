package com.ditchoom.sansio.call

import com.ditchoom.sansio.DrainStart
import com.ditchoom.sansio.ExperimentalSansIoApi
import com.ditchoom.sansio.Limits
import com.ditchoom.sansio.MachineFactory
import com.ditchoom.sansio.Observer
import com.ditchoom.sansio.ObserverLane
import com.ditchoom.sansio.PeerPolicy
import com.ditchoom.sansio.PeerRules
import com.ditchoom.sansio.Reconnect
import com.ditchoom.sansio.Replaying
import com.ditchoom.sansio.Session
import com.ditchoom.sansio.Violation
import com.ditchoom.sansio.Where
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
 * val session = Session(MqttMachines(), Limits.Default, Reconnect.Default, observer = log)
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

/**
 * The rules a protocol's machine asks, from this policy: what it tolerates, and facts told to its observer on
 * [Dispatchers.Default], never on the machine's lane. [at] names what they are about (a session, a link).
 */
@ExperimentalSansIoApi
public fun <V : Violation> PeerPolicy<V>.rules(at: Where): PeerRules<V> = rules(at, DefaultDrains)

/** Drains on [Dispatchers.Default]; what an observer throws reaches that thread's uncaught route. */
@ExperimentalSansIoApi
private object DefaultDrains : DrainStart {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("observer"))

    override fun start(lane: ObserverLane) {
        scope.launch { lane.drain() }
    }
}

/**
 * A [Session] whose [states] holds its state synchronously (see [SessionStates]) and whose [observer], if any, sees each
 * change as `SessionChanged` on [Dispatchers.Default].
 *
 * ```
 * val states = SessionStates()
 * val session = Session(MqttMachines(), Limits.Default, Reconnect.Default, states)
 * if (states.state.value is SessionState.Live) { … }   // never stale
 * ```
 */
@ExperimentalSansIoApi
@Suppress("ktlint:standard:function-naming")
public fun Session(
    machines: MachineFactory,
    limits: Limits,
    reconnect: Reconnect,
    states: SessionStates,
    observer: Observer = Observer.None,
): Session = Session(machines, limits, reconnect, observer, DefaultDrains, states)

/** As the other, keeping its inputs in [replaying] from this moment ([Replaying]): the calls made before it runs are kept too. */
@ExperimentalSansIoApi
@Suppress("ktlint:standard:function-naming")
public fun Session(
    machines: MachineFactory,
    limits: Limits,
    reconnect: Reconnect,
    states: SessionStates,
    observer: Observer,
    replaying: Replaying,
): Session = Session(machines, limits, reconnect, observer, DefaultDrains, states, replaying)
