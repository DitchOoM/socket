@file:OptIn(ExperimentalCoroutinesApi::class)

package com.ditchoom.socket.quic.core.edge

import com.ditchoom.socket.NetworkState
import com.ditchoom.socket.networkId
import com.ditchoom.socket.quic.core.conn.Carried
import com.ditchoom.socket.quic.core.observe.CallerSide
import com.ditchoom.socket.quic.core.observe.SingleOwner
import com.ditchoom.socket.quic.core.time.MonotonicClock
import com.ditchoom.socket.quic.core.time.Nanos
import com.ditchoom.socket.quic.core.udp.SocketPin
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
@SingleOwner(owner = "edge/StandbyReturn.kt")
internal sealed interface StandbyReturn {
    /** Not on the standby link, or on it while the platform names it: nothing is armed. */
    data object Idle : StandbyReturn

    /**
     * On the standby link while the platform names another: the default route is asked at [due], the [step]th time of
     * this schedule; the platform's state changing from [state] restarts the schedule at its first step.
     */
    class Parked(
        val step: Int,
        val due: Nanos,
        val state: NetworkState,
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

/** What a due of the return schedule asks of the feed. */
internal enum class Due { Ask, Stale }

/**
 * The return schedule of one client: parked on the standby link while the platform names another link, asking the
 * default route at 1 s doubling to 60 s; returned once the default route carries again. Only a change of the platform's
 * state restarts a parked schedule: the link addresses it reports flap on their own. The feed's coroutine only.
 */
@CallerSide
internal class ReturnSchedule(
    private val timer: FeedTimer,
) {
    private val schedule = MutableStateFlow<StandbyReturn>(StandbyReturn.Idle)

    /** The state standing now. */
    fun now(): StandbyReturn = schedule.value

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
                        is SocketPin.Default -> StandbyReturn.Returned(was.step, now + RETURN_HOLD_DOWN_NANOS)
                        is SocketPin.Network ->
                            if (!onStandby) {
                                StandbyReturn.Idle
                            } else if (state != was.state) {
                                parked(0, state, now)
                            } else {
                                was
                            }
                    }
                is StandbyReturn.Returned -> if (onStandby) parked(was.resumeAt, state, now) else was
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
            is StandbyReturn.Parked -> Due.Ask.also { schedule.value = parked(armed.step + 1, armed.state, timer.now()) }
            is StandbyReturn.Returned -> Due.Stale.also { schedule.value = StandbyReturn.Idle }
        }
    }

    private fun parked(
        step: Int,
        state: NetworkState,
        now: Nanos,
    ) = StandbyReturn.Parked(step, now + returnWait(step), state)
}

/** How long the [step]th wait of a return schedule is: 1 s, doubling to 60 s. */
internal fun returnWait(step: Int): Long = minOf(FIRST_RETURN_NANOS shl minOf(step, RETURN_SHIFT_CAP), LONGEST_RETURN_NANOS)

/** The first wait of a return schedule: 1 s. */
internal const val FIRST_RETURN_NANOS = 1_000_000_000L

/** The longest wait of a return schedule: 60 s. */
internal const val LONGEST_RETURN_NANOS = 60_000_000_000L

/** How long a return must hold before a move back onto the standby link no longer counts as a flap: 60 s. */
internal const val RETURN_HOLD_DOWN_NANOS = 60_000_000_000L

private const val RETURN_SHIFT_CAP = 6
