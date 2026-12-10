@file:OptIn(InternalSocketLoopApi::class)

package com.ditchoom.tcp.internal.seat

import com.ditchoom.transport.loop.HostSetting
import com.ditchoom.transport.loop.InternalSocketLoopApi
import com.ditchoom.transport.loop.LoopClock
import com.ditchoom.transport.loop.hostSetting

/**
 * Whether a contended link's free-link writer waits one dispatcher turn so the writers in that turn leave in its
 * `writev` ([Turn]), writes at once ([Immediate]), or chooses by what the link's own sends cost ([Adaptive], the
 * default on every OS). `-Dsocket.jvm.tcp.coalesce=turn|immediate|adaptive` overrides it (benchmarks).
 */
internal sealed interface WriteCoalescing {
    /** Always waits one turn on a contended link. */
    data object Turn : WriteCoalescing

    /** Always writes at once: the pre-coalescing path. */
    data object Immediate : WriteCoalescing

    /** Waits the turn only while the link's smoothed send cost is dear ([SendCost.Smoothed]). */
    data object Adaptive : WriteCoalescing

    /** A new link's cost gauge in this mode. */
    fun gauge(
        clock: LoopClock,
        start: SendCostLevel,
    ): SendCost =
        when (this) {
            Turn -> SendCost.Fixed(SendCostLevel.Dear)
            Immediate -> SendCost.Fixed(SendCostLevel.Cheap)
            Adaptive -> SendCost.Smoothed(clock, start)
        }

    companion object {
        const val PROPERTY = "socket.jvm.tcp.coalesce"

        /** The property's value as a mode; an unknown value fails loudly rather than pick one silently. */
        fun named(value: String): WriteCoalescing =
            when (value) {
                "turn" -> Turn
                "immediate" -> Immediate
                "adaptive" -> Adaptive
                else -> throw IllegalArgumentException("-D$PROPERTY takes turn, immediate or adaptive, got '$value'")
            }

        val platformDefault: WriteCoalescing by lazy(LazyThreadSafetyMode.PUBLICATION) {
            when (val set = hostSetting(PROPERTY)) {
                is HostSetting.Set -> named(set.value)
                HostSetting.Unset -> Adaptive
            }
        }
    }
}
