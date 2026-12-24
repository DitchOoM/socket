@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.quic.quiche.core.edge

import com.ditchoom.io.loop.CallerSide
import com.ditchoom.io.loop.Nanos
import com.ditchoom.io.loop.SingleOwner
import com.ditchoom.network.NetworkId
import com.ditchoom.network.NetworkState
import com.ditchoom.network.networkId
import com.ditchoom.quic.quiche.core.conn.Carried
import com.ditchoom.quic.quiche.core.time.LoopClock
import com.ditchoom.quic.quiche.core.time.sleeplessNanos
import com.ditchoom.quic.quiche.core.udp.SocketPin
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlin.time.Duration.Companion.nanoseconds

/** The time the network feed reads, and its waits: the monotonic clock, or a test's virtual one. */
internal interface FeedTimer {
    fun now(): Nanos

    /** The time of a clock that runs on while the device sleeps and [now] may stand still; from an origin of its own. */
    fun sleepless(): Nanos

    /** Suspends until [at], a time of [now]'s. */
    suspend fun until(at: Nanos)

    /** [clock] and the coroutine's own delay. */
    class OnClock(
        private val clock: LoopClock,
    ) : FeedTimer {
        override fun now(): Nanos = clock.now()

        override fun sleepless(): Nanos = Nanos(sleeplessNanos())

        override suspend fun until(at: Nanos) = delay((at - now()).coerceAtLeast(0L).nanoseconds)
    }
}

/**
 * Where a connection the standby link carries stands with its way back to the default route. Each state arms one wake
 * at its own deadline, and a wake for a state no longer standing is a no-op.
 */
@SingleOwner(owner = "edge/StandbyReturn.kt")
internal sealed interface StandbyReturn {
    /** Not on the standby link, or on it while the platform names it: nothing is armed. */
    data object Idle : StandbyReturn

    /**
     * On the standby link while the platform names another: the default route is asked at [due], the [step]th time of
     * this schedule; the platform's state changing from [state] restarts the schedule at its first step. The default route was left at [left].
     */
    class Parked(
        val step: Int,
        val due: Nanos,
        val state: NetworkState,
        val left: Nanos,
    ) : StandbyReturn

    /**
     * Back on the default route, over the network [on], since less than [RETURN_HOLD_DOWN_NANOS]: a move onto the standby link before [until] means
     * the route did not hold, and the schedule after it starts at [resumeAt], not its first step, unless the route is one that only
     * [Stop]s. Another network starts afresh. The route carries since [since], and was back as [came] says.
     */
    class Returned(
        val resumeAt: Int,
        val since: Nanos,
        val until: Nanos,
        val on: NetworkId,
        val came: Stop,
    ) : StandbyReturn
}

/** How long a default route that was left was away. */
internal enum class Stop {
    /** Back within [SHORT_STOP_NANOS] of the move off it: the route stops now and then, and a move for each stop is a needless one. */
    Short,

    Long,
}

/** What a due of the return schedule asks of the feed. */
internal enum class Due { Ask, Stale }

/**
 * The return schedule of one client: parked on the standby link while the platform names another link, asking the
 * default route at 1 s doubling to 60 s; returned once the default route carries again. Each return that does not hold
 * [RETURN_HOLD_DOWN_NANOS] makes the first wait of the next one four times longer, up to [LONGEST_FIRST_RETURN_NANOS], so a
 * route that keeps failing is not swung back to once a minute. A route that was back after a [Stop.Short] and then held for
 * [HELD_NANOS] is asked at the first wait again: it works, and the standby link may cost its user money. Only a change of the platform's
 * state restarts a parked schedule: the link addresses it reports flap on their own. The feed's coroutine only.
 */
@CallerSide
internal class ReturnSchedule(
    private val timer: FeedTimer,
) {
    private val schedule = MutableStateFlow<StandbyReturn>(StandbyReturn.Idle)

    /** The state standing now. */
    fun now(): StandbyReturn = schedule.value

    /**
     * How long the network [on] was away when the connection last left it, if it returned there within [RETURN_HOLD_DOWN_NANOS]; [Stop.Long]
     * of one that was not left.
     */
    fun lastStop(on: NetworkId): Stop =
        when (val now = schedule.value) {
            is StandbyReturn.Returned -> if (now.on == on) now.came else Stop.Long
            is StandbyReturn.Idle, is StandbyReturn.Parked -> Stop.Long
        }

    /** Each due of the schedule, the state that armed it with it. */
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

    /** The schedule for the platform's [state] while [carried] carries. */
    fun reconcile(
        state: NetworkState,
        carried: Carried,
    ) {
        val now = timer.now()
        val onStandby =
            when (carried.pin) {
                is SocketPin.Network -> state.networkId != carried.network
                is SocketPin.Default -> false
            }
        val next =
            when (val was = schedule.value) {
                is StandbyReturn.Idle -> if (onStandby) parked(0, state, now) else was
                is StandbyReturn.Parked ->
                    when (carried.pin) {
                        is SocketPin.Default ->
                            StandbyReturn.Returned(
                                was.step + 1,
                                now,
                                now + RETURN_HOLD_DOWN_NANOS,
                                state.networkId,
                                if (now - was.left <= SHORT_STOP_NANOS) Stop.Short else Stop.Long,
                            )
                        is SocketPin.Network ->
                            if (!onStandby) {
                                StandbyReturn.Idle
                            } else if (state != was.state) {
                                parked(0, state, now)
                            } else {
                                was
                            }
                    }
                is StandbyReturn.Returned ->
                    when {
                        onStandby && state.networkId == was.on ->
                            if (was.came == Stop.Short && now - was.since >= HELD_NANOS) {
                                parked(0, state, now)
                            } else {
                                parked(was.resumeAt, state, now, firstReturnWait(was.resumeAt))
                            }
                        onStandby -> parked(0, state, now)
                        else -> was
                    }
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
            is StandbyReturn.Parked ->
                Due.Ask.also {
                    val step = asked(armed.step)
                    schedule.value = StandbyReturn.Parked(step, timer.now() + returnWait(step), armed.state, armed.left)
                }
            is StandbyReturn.Returned -> Due.Stale.also { schedule.value = StandbyReturn.Idle }
        }
    }

    /** The step after an ask at [step]: the waits between asks of one schedule stop growing at a minute. */
    private fun asked(step: Int): Int = if (step < RETURN_SHIFT_CAP) step + 1 else step

    private fun parked(
        step: Int,
        state: NetworkState,
        now: Nanos,
        wait: Long = returnWait(step),
    ) = StandbyReturn.Parked(step, now + wait, state, left = now)
}

/** How long the [step]th wait of a return schedule is: 1 s, doubling to 60 s. */
internal fun returnWait(step: Int): Long = minOf(FIRST_RETURN_NANOS shl minOf(step, RETURN_SHIFT_CAP), LONGEST_RETURN_NANOS)

/** How long the first wait of a return schedule that starts at [step] is: 1 s doubled [step] times, to 5 min. */
internal fun firstReturnWait(step: Int): Long =
    minOf(FIRST_RETURN_NANOS shl minOf(step, FIRST_RETURN_SHIFT_CAP), LONGEST_FIRST_RETURN_NANOS)

/** The longest first wait, after returns that did not hold: 5 min, as the standby link may cost its user money meanwhile. */
internal const val LONGEST_FIRST_RETURN_NANOS = 300_000_000_000L

/** The first wait of a return schedule: 1 s. */
internal const val FIRST_RETURN_NANOS = 1_000_000_000L

/** The longest wait of a return schedule: 60 s. */
internal const val LONGEST_RETURN_NANOS = 60_000_000_000L

/** How long a return must hold before a move back onto the standby link no longer counts against the route: 10 min. */
internal const val RETURN_HOLD_DOWN_NANOS = 600_000_000_000L

/** The longest a route is away for its stop to be a short one: 15 s. */
internal const val SHORT_STOP_NANOS = 15_000_000_000L

/** How long a route must carry after a short stop to be one that works: 15 s. */
internal const val HELD_NANOS = 15_000_000_000L

private const val RETURN_SHIFT_CAP = 6
private const val FIRST_RETURN_SHIFT_CAP = 9
