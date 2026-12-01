@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.networkId
import com.ditchoom.socket.quic.PathKey
import com.ditchoom.socket.quic.StandbyLink
import com.ditchoom.socket.quic.core.conn.Carried
import com.ditchoom.socket.quic.core.observe.CallerSide
import com.ditchoom.socket.quic.core.observe.SingleOwner
import com.ditchoom.socket.quic.core.path.PathNews
import com.ditchoom.socket.quic.core.path.Told
import com.ditchoom.socket.quic.core.time.MonotonicClock
import com.ditchoom.socket.quic.core.time.Nanos
import com.ditchoom.socket.quic.core.udp.SocketPin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.nanoseconds

/** The time the network feed reads, and its waits: the monotonic clock, or a test's virtual one. */
internal interface FeedTimer {
    fun now(): Nanos

    /** Suspends until [at]. */
    suspend fun until(at: Nanos)

    /** The monotonic clock and the coroutine's own delay. */
    object Monotonic : FeedTimer {
        override fun now(): Nanos = MonotonicClock.now()

        override suspend fun until(at: Nanos) = delay((at - now()).coerceAtLeast(0L).nanoseconds)
    }
}

/**
 * Where a connection the standby link carries stands with its way back to the default route. Each state arms one wake
 * at its own deadline, and a wake for a state no longer standing is a no-op.
 */
@SingleOwner(owner = "edge/StandbyWatch.kt")
internal sealed interface StandbyReturn {
    /** Not on the standby link, or on it while the platform names it: nothing is armed. */
    data object Idle : StandbyReturn

    /**
     * On the standby link while the platform names another: the default route is asked at [due], the [step]th time of
     * this schedule; a reading other than [reading] restarts the schedule at its first step.
     */
    class Parked(
        val step: Int,
        val due: Nanos,
        val reading: MonitorReading,
    ) : StandbyReturn

    /**
     * Back on the default route since less than [RETURN_HOLD_DOWN_NANOS]: a move onto the standby link before [until] is a
     * flap, and the schedule after it starts at [resumeAt], not its first step.
     */
    class Returned(
        val resumeAt: Int,
        val until: Nanos,
    ) : StandbyReturn
}

/** Whether a client holds its standby link. */
@SingleOwner(owner = "edge/StandbyWatch.kt")
private sealed interface Holding {
    data object NotHeld : Holding

    class Held(
        val hold: StandbyHold,
        val watcher: Job,
    ) : Holding
}

/** Where a silence moves a connection: onto the standby link with [pin], or as the default route's rebind decides. */
internal sealed interface Onto {
    data object DefaultRoute : Onto

    class Standby(
        val pin: SocketPin.Network,
    ) : Onto
}

/**
 * A client's standby link as its network feed holds it: the claim on the platform's link, taken while the caller asks
 * for [StandbyLink.KeepCellularReady] and released on [StandbyLink.OnDemand] or at the feed's end, exactly once each; and
 * the return schedule ([StandbyReturn]) while the standby link carries. Each ask of [door] is taken once, by its
 * ticket. The feed's coroutine only.
 */
@CallerSide
internal class StandbyWatch(
    private val door: StandbyDoor,
    private val timer: FeedTimer,
) {
    private var holding: Holding = Holding.NotHeld

    /** The ticket of the last ask taken; asks are numbered from 1, so none was taken at 0. */
    private var applied = 0L

    /** The silence a move onto the standby link was last asked for; silences are counted from 1. */
    private var pinnedFor = 0L
    private val schedule = MutableStateFlow<StandbyReturn>(StandbyReturn.Idle)

    /** Each due of the return schedule, the state that armed it with it. */
    fun dues(): Flow<StandbyReturn> =
        schedule.flatMapLatest { armed ->
            when (armed) {
                is StandbyReturn.Idle -> emptyFlow()
                is StandbyReturn.Parked -> after(armed.due, armed)
                is StandbyReturn.Returned -> after(armed.until, armed)
            }
        }

    private fun after(
        at: Nanos,
        armed: StandbyReturn,
    ): Flow<StandbyReturn> =
        flow {
            timer.until(at)
            emit(armed)
        }

    /**
     * Takes the caller's last ask, if not taken yet: a hold is claimed for [StandbyLink.KeepCellularReady] on a
     * connection still [open], its changes waking the feed through [scope]'s [wake]; [StandbyLink.OnDemand] releases
     * it and has [target] give up a move onto it not yet carrying.
     */
    fun take(
        scope: CoroutineScope,
        target: FeedTarget,
        wake: () -> Unit,
    ) {
        val asks =
            when (door) {
                is StandbyDoor.Shut -> return
                is StandbyDoor.Open -> door
            }
        val ask = asks.asks.read()
        if (ask.ticket == applied) return
        applied = ask.ticket
        when (ask.link) {
            is StandbyLink.KeepCellularReady ->
                when (holding) {
                    is Holding.Held -> Unit
                    is Holding.NotHeld ->
                        when (target.end()) {
                            is EdgeEnd.Ended -> Unit
                            is EdgeEnd.Open -> {
                                val hold = asks.source.take()
                                holding = Holding.Held(hold, scope.launch { hold.changes.collect { wake() } })
                            }
                        }
                }
            is StandbyLink.OnDemand -> {
                release()
                target.unpinned()
            }
        }
    }

    /**
     * Where the silence [told] moves the connection [carried] carries: onto the standby link while one is held and
     * attached, the default route carries, and this silence has not asked for it yet; else as the default route's
     * rebind decides.
     */
    fun onto(
        told: Told,
        carried: Carried,
    ): Onto {
        if (told.news !is PathNews.Silent || told.silences == pinnedFor) return Onto.DefaultRoute
        when (carried.pin) {
            is SocketPin.Network -> return Onto.DefaultRoute
            is SocketPin.Default -> Unit
        }
        val held =
            when (val h = holding) {
                is Holding.NotHeld -> return Onto.DefaultRoute
                is Holding.Held -> h
            }
        return when (val now = held.hold.now()) {
            is StandbyNow.Unattached -> Onto.DefaultRoute
            is StandbyNow.Attached -> Onto.Standby(now.pin).also { pinnedFor = told.silences }
        }
    }

    /**
     * The schedule for [reading] while [carried] carries: parked on the standby link while the platform names another,
     * returned once the default route carries again, idle once the platform names the standby link.
     */
    fun reconcile(
        reading: MonitorReading,
        carried: Carried,
    ) {
        val now = timer.now()
        val onStandby =
            when (carried.pin) {
                is SocketPin.Network -> reading.state.networkId != carried.network
                is SocketPin.Default -> false
            }
        val next =
            when (val was = schedule.value) {
                is StandbyReturn.Idle -> if (onStandby) parked(0, reading, now) else was
                is StandbyReturn.Parked ->
                    when (carried.pin) {
                        is SocketPin.Default -> StandbyReturn.Returned(was.step, now + RETURN_HOLD_DOWN_NANOS)
                        is SocketPin.Network ->
                            if (!onStandby) {
                                StandbyReturn.Idle
                            } else if (reading != was.reading) {
                                parked(0, reading, now)
                            } else {
                                was
                            }
                    }
                is StandbyReturn.Returned -> if (onStandby) parked(was.resumeAt, reading, now) else was
            }
        if (next !== schedule.value) schedule.value = next
    }

    /**
     * The wake [armed] set fell due: a parked schedule asks the default route ([Due.Ask]) and waits twice as long for the
     * next; a hold-down ends. A wake for a state no longer standing does nothing.
     */
    fun due(armed: StandbyReturn): Due {
        if (armed !== schedule.value) return Due.Stale
        return when (armed) {
            is StandbyReturn.Idle -> Due.Stale
            is StandbyReturn.Parked -> Due.Ask.also { schedule.value = parked(armed.step + 1, armed.reading, timer.now()) }
            is StandbyReturn.Returned -> Due.Stale.also { schedule.value = StandbyReturn.Idle }
        }
    }

    /** Releases the hold, if one is held: at [StandbyLink.OnDemand] and at the feed's end, once. */
    fun release() {
        when (val h = holding) {
            is Holding.NotHeld -> Unit
            is Holding.Held -> {
                holding = Holding.NotHeld
                h.watcher.cancel()
                h.hold.release()
            }
        }
    }

    private fun parked(
        step: Int,
        reading: MonitorReading,
        now: Nanos,
    ) = StandbyReturn.Parked(step, now + returnWait(step), reading)

    /** What a due of the return schedule asks of the feed. */
    enum class Due { Ask, Stale }
}

/** The socket a move onto the standby link binds: any address of [carrying]'s family, on a port of its own. */
internal fun standbyBind(carrying: PathKey): PathKey = PathKey(carrying.family, 0, 0L, 0L)

/** How long the [step]th wait of a return schedule is: 1 s, doubling to 60 s. */
internal fun returnWait(step: Int): Long = minOf(FIRST_RETURN_NANOS shl minOf(step, RETURN_SHIFT_CAP), LONGEST_RETURN_NANOS)

/** The first wait of a return schedule: 1 s. */
internal const val FIRST_RETURN_NANOS = 1_000_000_000L

/** The longest wait of a return schedule: 60 s. */
internal const val LONGEST_RETURN_NANOS = 60_000_000_000L

/** How long a return must hold before a move back onto the standby link no longer counts as a flap: 60 s. */
internal const val RETURN_HOLD_DOWN_NANOS = 60_000_000_000L

private const val RETURN_SHIFT_CAP = 6
