@file:OptIn(ExperimentalAtomicApi::class)

package com.ditchoom.quic.quiche.core.sched

import com.ditchoom.io.loop.Published
import com.ditchoom.quic.quiche.core.udp.SocketFault
import com.ditchoom.quic.quiche.core.udp.SocketTicket
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

internal sealed interface SocketHealth {
    /** The life of socket [ticket]: each socket that takes over is a [Live] of its own, so a failure is told of the socket it was seen on. */
    class Live(
        val ticket: SocketTicket,
    ) : SocketHealth

    class Dead(
        val fault: SocketFault,
    ) : SocketHealth
}

/** Whether this call was the one that ended the socket. */
internal enum class Death { First, Already }

/** The carrying socket's health: Live to Dead, written by whoever sees it die first, until another socket carries ([replaced]). Any thread reads it. */
@Published
internal class HealthCell {
    private val state = AtomicReference<SocketHealth>(SocketHealth.Live(SocketTicket.FIRST))

    fun view(): SocketHealth = state.load()

    /** The socket seen as [on] failed for good; one that no longer carries changes nothing. */
    fun died(
        on: SocketHealth,
        fault: SocketFault,
    ): Death =
        when (on) {
            is SocketHealth.Live -> if (state.compareAndSet(on, SocketHealth.Dead(fault))) Death.First else Death.Already
            is SocketHealth.Dead -> Death.Already
        }

    /** Socket [ticket] carries from now on. */
    fun replaced(ticket: SocketTicket) = state.store(SocketHealth.Live(ticket))
}
